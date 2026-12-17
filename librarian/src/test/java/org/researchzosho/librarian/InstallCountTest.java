package org.researchzosho.librarian;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Main;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The install count and the check it rides (0.8.8), against stand-ins for researchzosho.org and GitHub on the loopback and a made-up
 * clock: exactly which requests carry the id and which do not; the id from a fresh install's first check; at most one id in 24 hours and one
 * check a day in any state of the disk, the site or the network; the switch for the whole install; the processes that never check; the
 * notice read by a person; and the whole request.
 */
class InstallCountTest {

    static final long MIN = 60_000L, HOUR = 60 * MIN, DAY = 24 * HOUR;
    /** Day n of the made-up year, a minute later each day, so a day's check is always due after the day before's. */
    static long day(int n) { return Instant.parse("2026-03-02T10:00:00Z").toEpochMilli() + n * (DAY + MIN); }

    @TempDir Path home;
    String realHome;
    StandIn sites;
    final AtomicLong now = new AtomicLong(day(0));
    final Map<String, String> env = new HashMap<>();
    final List<String> said = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        InstallCount.forget();
        sites = new StandIn();
        VersionStandIns.use("0.8.8", now::get, sites.site(), sites.github());
        InstallCount.NOW = now::get;
        InstallCount.ENV = env::get;
        InstallCount.TERMINAL = () -> false;
        InstallCount.SAY = said::add;
    }

    @AfterEach
    void tearDown() {
        VersionStandIns.reset();
        InstallCount.NOW = System::currentTimeMillis;
        InstallCount.ENV = System::getenv;
        InstallCount.TERMINAL = Interaction::interactive;
        InstallCount.SAY = InstallCount::onTheTerminal;
        InstallCount.forget();
        Updater.sleeper = Thread::sleep;
        Updater.nightRandom = new Random();
        WebAccess.OVERRIDE = null; WebAccess.LOCAL_OVERRIDE = null;
        sites.close();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    // ── the stand-ins ─────────────────────────────────────────────────────────────────────────────────────────────

    /** researchzosho.org's /v1/latest and GitHub's latest release, on one loopback port; every request written down whole. */
    static final class StandIn implements AutoCloseable {
        final HttpServer server;
        final List<String> site = new CopyOnWriteArrayList<>(), github = new CopyOnWriteArrayList<>();
        final List<Map<String, String>> siteHeaders = new CopyOnWriteArrayList<>(), githubHeaders = new CopyOnWriteArrayList<>();
        volatile int siteStatus = 200, githubStatus = 200;
        volatile String siteBody = "{\"latest\":\"0.8.8\"}", githubTag = "v0.8.8";

        StandIn() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v1/latest", x -> answer(x, site, siteHeaders, siteStatus, siteBody));
            server.createContext("/repos/Wyrdsekai/researchzosho/releases/latest", x -> answer(x, github, githubHeaders, githubStatus, "{\"tag_name\":\"" + githubTag + "\",\"name\":\"a release\"}"));
            server.start();
        }

        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        String site() { return base() + "/v1/latest"; }
        String github() { return base() + "/repos/Wyrdsekai/researchzosho/releases/latest"; }
        String host() { return "127.0.0.1:" + server.getAddress().getPort(); }
        long withId() { return site.stream().filter(s -> s.contains("&id=")).count(); }

        private static void answer(HttpExchange x, List<String> lines, List<Map<String, String>> headers, int status, String body) throws IOException {
            Map<String, String> h = new TreeMap<>();
            x.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
            headers.add(h);
            lines.add(x.getRequestMethod() + " " + x.getRequestURI() + " " + x.getProtocol());
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        }

        @Override public void close() { server.stop(0); }
    }

    static final String OS = VersionStandIns.os(System.getProperty("os.name", "")), ARCH = VersionStandIns.arch(System.getProperty("os.arch", ""));

    /** The site's request line as the check must make it, with nothing else. */
    static String line(String version, String id, String why) {
        return "GET /v1/latest?v=" + version + "&os=" + OS + "&arch=" + ARCH + (id == null ? "" : "&id=" + id + "&why=" + why) + " HTTP/1.1";
    }

    Path idFile() { return Config.home().resolve("install-id"); }
    String id() throws IOException { return Files.readString(idFile(), StandardCharsets.UTF_8).strip(); }

    /** The day's automatic check at day {@code n}; what the site was asked then, or null when it was not. */
    String checkOn(int n) {
        now.set(day(n));
        int before = sites.site.size();
        Version.checkIfDue();
        assertTrue(sites.site.size() - before <= 1, "one request to the site at most, day " + n);
        return sites.site.size() > before ? sites.site.get(sites.site.size() - 1) : null;
    }


    static String lastWhy(String line) { var m = Pattern.compile("&why=(\\w+) ").matcher(line == null ? "" : line); return m.find() ? m.group(1) : null; }

    // ── which checks carry the id ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theIdRidesTheChecksAtInstallAtAnUpdateAndOnceAMonthAndStaysOwedWhileTheSiteIsDown() throws Exception {
        String installed = checkOn(1);
        String id = id();
        assertTrue(id.matches("[0-9a-f]{32}"), id);
        assertEquals(line("0.8.8", id, "install"), installed, "a fresh install's first check, with no notice shown anywhere: install");
        assertEquals(List.of(), said, "the instrument: no notice was shown");
        assertNull(checkOn(1), "the same day: no second check");
        assertEquals(line("0.8.8", null, null), checkOn(2));
        assertEquals(line("0.8.8", null, null), checkOn(30), "29 days after the site accepted it: no id");
        assertEquals(line("0.8.8", id, "month"), checkOn(31), "30 days after: month");
        assertEquals(line("0.8.8", null, null), checkOn(32));
        VersionStandIns.running("0.8.9");
        assertEquals(line("0.8.9", id, "update"), checkOn(33), "the first check after the version changed: update");
        assertEquals(line("0.8.9", null, null), checkOn(34));
        sites.siteStatus = 503;   // the site is down for a week, from the day a month is owed; GitHub answers
        sites.githubTag = "v0.8.9";
        int before = sites.github.size();
        for (int d = 63; d < 70; d++) assertEquals(line("0.8.9", id, "month"), checkOn(d), "owed until the site accepts it, once a day, day " + d);
        assertEquals(7, sites.github.size() - before, "GitHub answered each day the site did not");
        for (String g : sites.github) assertEquals("GET /repos/Wyrdsekai/researchzosho/releases/latest HTTP/1.1", g, "GitHub never gets the id");
        sites.siteStatus = 200;
        sites.siteBody = "{\"latest\":\"0.8.9\"}";
        assertEquals(line("0.8.9", id, "month"), checkOn(70), "the site back: the id it was owed");
        assertEquals(line("0.8.9", null, null), checkOn(71), "and then none");
        assertEquals(id, id(), "one id all year");
        Files.delete(idFile());
        assertEquals("install", lastWhy(checkOn(72)), "a deleted id file: a new id, sent as a new install's");
        assertNotEquals(id, id());
    }

    /** The reader's probe 2, as a test, and a week of it: the site gives 500 and GitHub 403, and the check is called every hour. */
    @Test
    void whenNobodyAnswersWellTheCheckBacksOffAndTheIdIsTriedOnceADay() throws Exception {
        sites.siteStatus = 500; sites.githubStatus = 403;
        long start = day(0);
        List<Integer> perDay = new ArrayList<>(), idsPerDay = new ArrayList<>();
        int s0 = 0; long i0 = 0;
        for (int h = 0; h < 7 * 24; h++) {
            now.set(start + h * (HOUR + MIN));
            Version.checkIfDue();
            if (h % 24 == 23) { perDay.add(sites.site.size() - s0); idsPerDay.add((int) (sites.withId() - i0)); s0 = sites.site.size(); i0 = sites.withId(); }
        }
        // the back-off: an hour, two, four, eight, then a day; the id at most once in 24 hours
        assertEquals(List.of(5, 1, 1, 1, 1, 1, 1), perDay, "requests to the site, day by day, in a week where nobody answers well");
        for (int n : idsPerDay) assertTrue(n <= 1, "the id at most once a day: " + idsPerDay);
        assertEquals(sites.site.size(), sites.github.size(), "GitHub is asked each time the site fails, never more");
        for (String g : sites.github) assertFalse(g.contains("id="), g);
        sites.siteStatus = 200;   // the site answers again
        now.set(start + 8 * DAY);
        Version.checkIfDue();
        assertEquals("install", lastWhy(sites.site.get(sites.site.size() - 1)), "the id it owed, at the first check that may carry it");
        assertTrue(Files.readString(Config.home().resolve("version-check"), StandardCharsets.UTF_8).contains("failures = \n"), "the failures forgotten");
        now.set(start + 9 * DAY + MIN);
        int before = sites.site.size();
        Version.checkIfDue();
        assertEquals(before + 1, sites.site.size(), "the first good answer brings back the day's rhythm: a day later, one check");
        assertNull(lastWhy(sites.site.get(sites.site.size() - 1)), "accepted: no id");
        now.set(start + 9 * DAY + 2 * HOUR);
        Version.checkIfDue();
        assertEquals(before + 1, sites.site.size(), "and none two hours after it");
    }

    /** The owner's word: the purpose is to count installs, so the id goes from a fresh install's first check, notice or not. */
    @Test
    void aFreshInstallsFirstCheckCarriesTheIdWithNoNoticeShown() throws Exception {
        now.set(day(0));
        VersionStandIns.atTheEnd(5_000);   // what status does after its output: no terminal here, so no notice
        assertEquals(List.of(), said, "no notice was shown anywhere");
        assertFalse(InstallCount.told());
        assertEquals(line("0.8.8", id(), "install"), sites.site.get(0), "the first check carries the id");
        assertTrue(InstallCount.statusLine().startsWith("install count: on. The id made for this install was last sent on 2026-03-02, with 0.8.8."), InstallCount.statusLine());
        // the notice is still shown once at a terminal, as information, and holds nothing back
        InstallCount.TERMINAL = () -> true;
        now.set(day(1));
        InstallCount.atStart(new String[]{"status"});
        InstallCount.atStart(new String[]{"status"});
        assertEquals(1, said.size(), "the notice, once, on the terminal");
        VersionStandIns.atTheEnd(5_000);
        assertNull(lastWhy(sites.site.get(1)), "the next day's check: none, the id was accepted");
        for (int h = 1; h < 24; h++) { now.set(day(1) + h * HOUR); Version.checkIfDue(); }
        assertEquals(2, sites.site.size(), "a check a day");
    }

    @Test
    void whenTheSiteGivesNoVersionGitHubIsAskedAndTheSiteAgainAtTheNextCheck() throws Exception {
        String[][] bad = {{"404", "{\"latest\":\"0.9.1\"}"}, {"200", "<html>moved</html>"}, {"200", "{\"latest\":\"0.9\"}"}, {"200", "{\"latest\":\"0.9.1\",\"more\":1}"}, {"301", ""}};
        sites.githubTag = "v0.9.0";
        int d = 0;
        for (String[] b : bad) {
            sites.siteStatus = Integer.parseInt(b[0]); sites.siteBody = b[1];
            int asked = sites.github.size();
            assertNotNull(checkOn(d++), "the site first, always");
            assertEquals(asked + 1, sites.github.size(), "then GitHub, when the site said " + b[0] + " " + b[1]);
            assertEquals("0.9.0", Version.latestCached(), "GitHub's answer is the one kept");
        }
        HttpServer gone = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = gone.getAddress().getPort();
        gone.stop(0);
        VersionStandIns.use("0.8.8", now::get, "http://127.0.0.1:" + port + "/v1/latest", sites.github());   // nothing listens there now
        int asked = sites.github.size();
        now.set(day(d++)); Version.checkIfDue();
        assertEquals(asked + 1, sites.github.size(), "no connection at all: GitHub");
        VersionStandIns.use("0.8.8", now::get, sites.site(), sites.github());
        sites.siteStatus = 200; sites.siteBody = "{\"latest\":\"0.9.1\"}";
        asked = sites.github.size();
        assertEquals(line("0.8.8", null, null), checkOn(d), "the next day the site is asked again");
        assertEquals(asked, sites.github.size(), "and GitHub is not, while the site answers");
        assertEquals("0.9.1", Version.latestCached());
    }

    @Test
    void aLateFileOnTheSiteHidesAReleaseForAWeekAtMostAndNeverOffersAnOlderOne() throws Exception {
        sites.siteBody = "{\"latest\":\"0.8.8\"}";   // the site's deploy is late: GitHub has 0.8.9
        sites.githubTag = "v0.8.9";
        checkOn(0);
        for (int d = 1; d < 7; d++) checkOn(d);
        assertEquals(0, sites.github.size(), "a week of the site answering: GitHub not asked");
        assertEquals("0.8.8", Version.latestCached());
        checkOn(7);
        assertEquals(1, sites.github.size(), "a week on, GitHub as well, once");
        assertEquals("0.8.9", Version.latestCached(), "and the newer of the two is kept");
        checkOn(8);
        assertEquals("0.8.9", Version.latestCached(), "the next day the site's older answer does not hide it again");
        assertEquals(1, sites.github.size());
        VersionStandIns.running("0.9.0");   // a release the site's file does not name yet, older on the site than what runs
        sites.githubTag = "v0.9.0";
        checkOn(9);
        assertEquals("0.9.0", Version.latestCached(), "nothing newer: never an older version as the latest");
        assertEquals("0.9.0", Version.latest(), "asked by hand too");
        assertEquals(line("0.9.0", null, null), sites.site.get(sites.site.size() - 1), "by hand: no id");
    }

    // ── one check a day, in any state of the disk ──────────────────────────────────────────────────────────────────────

    @Test
    void oneCheckADayAcrossRestartsAndAfterOneNobodyAnsweredTheBackOff() throws Exception {
        VersionStandIns.service();
        now.set(day(0));
        Version.checkIfDue();
        assertEquals(1, sites.site.size());
        for (long m : new long[]{1, 60, 600, 23 * 60}) {   // restarted again and again within the day: the disk holds it
            VersionStandIns.restart(); VersionStandIns.service(); InstallCount.forget();
            now.set(day(0) + m * MIN); Version.checkIfDue(); Version.latestCached(); VersionStandIns.settle();
        }
        assertEquals(1, sites.site.size(), "no second check within the day");
        assertTrue(Files.readString(Config.home().resolve("version-check")).contains("asked = " + Instant.ofEpochMilli(day(0))), "the attempt is on the disk");
        sites.siteStatus = 503; sites.githubStatus = 503;   // nobody answers
        checkOn(1);
        now.set(day(1) + 30 * MIN); VersionStandIns.restart(); Version.checkIfDue();
        assertEquals(2, sites.site.size(), "half an hour after a check nobody answered: none");
        sites.siteStatus = 200;
        now.set(day(1) + 61 * MIN); VersionStandIns.restart(); Version.checkIfDue();
        assertEquals(3, sites.site.size(), "an hour after: one");
        // the check behind the pages of a service: one in the background, the same question, the id once the notice was read
        now.set(day(5)); VersionStandIns.service();
        Version.latestCached();
        VersionStandIns.settle();
        assertEquals(line("0.8.8", null, null), sites.site.get(sites.site.size() - 1), "the check behind the pages, in the background; no id, it went with the first check");
        assertEquals("install", lastWhy(sites.site.get(0)), "which carried it");
    }

    /** The reader's probe 1, as a test: the settings folder cannot be written (a full disk, a read-only volume), and the id is owed. */
    @Test
    void aSettingsFolderThatCannotBeWrittenAsksOnceAndSendsNoId() throws Exception {
        now.set(day(0));
        Version.checkIfDue();
        assertEquals(1, sites.withId(), "the install's id, accepted");
        now.set(day(31));   // a month on: the id is owed
        VersionStandIns.restart();   // a new process, with nothing in memory
        // from here no file of the settings folder can be written: a folder stands where each file's temporary copy goes
        for (String f : new String[]{"version-check.tmp", "install-count.tmp", "install-id.tmp"}) Files.createDirectories(Config.home().resolve(f));
        int before = sites.site.size(); long idsBefore = sites.withId();
        for (int i = 0; i < 20; i++) { now.addAndGet(MIN); Version.checkIfDue(); }
        VersionStandIns.service();
        for (int i = 0; i < 10; i++) { now.addAndGet(MIN); Version.latestCached(); VersionStandIns.settle(); }
        assertEquals(1, sites.site.size() - before, "30 calls in 30 minutes: one request");
        assertEquals(0, sites.withId() - idsBefore, "and no id: its mark could not be written");
    }

    @Test
    void theNightlyRoadWaitsARandomTimeOfAtMostAnHourThenMakesTheDaysCheck(@TempDir Path lib) throws Exception {
        Random seeded = new Random(20261210L), again = new Random(20261210L);
        for (int i = 0; i < 10_000; i++) {
            long w = Updater.nightWait(seeded);
            assertTrue(w >= 0 && w <= Updater.NIGHT_SPREAD_MS, "within the hour: " + w);
            assertEquals(w, Updater.nightWait(again), "the same seed, the same waits");
        }
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        List<Long> waited = new ArrayList<>();
        List<Integer> askedWhenWaiting = new ArrayList<>();
        Updater.sleeper = ms -> { waited.add(ms); askedWhenWaiting.add(sites.site.size()); };
        Updater.nightRandom = new Random(7);
        long expect = Updater.nightWait(new Random(7));
        now.set(day(0));
        assertEquals("", Updater.nightly(store), "check mode: nothing installed");
        assertEquals(List.of(expect), waited, "the seeded wait");
        assertEquals(List.of(0), askedWhenWaiting, "the wait comes before the check");
        assertEquals(List.of(line("0.8.8", id(), "install")), sites.site, "check mode checks too, and the install's first check carries the id");
        Config.set("RESEARCHZOSHO_UPDATE", "off"); Config.invalidate();
        now.set(day(1));
        Updater.nightly(store);
        assertEquals(1, waited.size(), "updates off: no wait");
        assertEquals(1, sites.site.size(), "and no check");
    }

    // ── the switch, for the whole install ──────────────────────────────────────────────────────────────────────────

    @Test
    void theSettingAndDoNotTrackTurnTheIdOffAndLeaveAnIdFileAlone() throws Exception {
        Files.createDirectories(Config.home());
        String kept = "00112233445566778899aabbccddeeff";
        Files.writeString(idFile(), kept + "\n");
        FileTime mtime = FileTime.fromMillis(day(-3));
        Files.setLastModifiedTime(idFile(), mtime);
        Config.set(InstallCount.SETTING, "off"); Config.invalidate();
        assertEquals(line("0.8.8", null, null), checkOn(0), "install_count off: the check goes on, with no id");
        assertTrue(InstallCount.statusLine().startsWith("install count: off (install_count is off)"), InstallCount.statusLine());
        Config.set(InstallCount.SETTING, ""); Config.invalidate();
        for (String v : new String[]{"1", "true", "yes"}) {
            env.put("DO_NOT_TRACK", v);
            assertEquals(line("0.8.8", null, null), checkOn(sites.site.size()), "DO_NOT_TRACK=" + v);
        }
        assertEquals(kept + "\n", Files.readString(idFile()), "the id file is left as it was");
        assertEquals(mtime, Files.getLastModifiedTime(idFile()), "not even written again");
        env.put("DO_NOT_TRACK", "0");
        assertNull(lastWhy(checkOn(sites.site.size())), "DO_NOT_TRACK=0 in this process, but another saw it set: the install keeps to it");
        Settings.set(Settings.named("install_count"), "on"); Config.invalidate();
        assertEquals(line("0.8.8", kept, "install"), checkOn(sites.site.size()), "settings set install_count on takes it back: the id goes");
        env.put("DO_NOT_TRACK", "");
        assertNull(lastWhy(checkOn(sites.site.size())), "nor an empty one; and nothing is owed now");
    }

    /** DO_NOT_TRACK in the person's shell, and a service started at login without it: the install keeps to the person's word. */
    @Test
    void doNotTrackSeenByOneProcessHoldsForEveryProcessOfTheInstall(@TempDir Path lib) throws Exception {
        InstallCount.forget();
        Files.deleteIfExists(Config.home().resolve("install-count"));   // the notice not shown yet: the band would be shown
        env.put("DO_NOT_TRACK", "1");
        assertTrue(InstallCount.statusLine().startsWith("install count: off since 2026-03-02: DO_NOT_TRACK was set. To turn it on: researchzosho settings set install_count on."), InstallCount.statusLine());
        // the service: another process, with no DO_NOT_TRACK
        env.remove("DO_NOT_TRACK"); InstallCount.forget(); VersionStandIns.restart();
        assertEquals("DO_NOT_TRACK was set", InstallCount.whyOff());
        assertTrue(InstallCount.statusLine().startsWith("install count: off since 2026-03-02: DO_NOT_TRACK was set."), "the same from every process: " + InstallCount.statusLine());
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        assertFalse(Pages.page(store, Patrons.Patron.OWNER_WEB, "Keep", "", 0, null).contains("role=\"note\""), "no band");
        InstallCount.TERMINAL = () -> true;
        InstallCount.atStart(new String[]{"status"});
        assertEquals(List.of(), said, "no notice");
        InstallCount.told("terminal");   // even an install told before
        now.set(day(5));
        assertNull(lastWhy(checkOn(5)), "no id");
        assertFalse(Files.exists(idFile()), "and none made");
        Settings.set(Settings.named("install_count"), "on"); Config.invalidate();
        assertNull(InstallCount.whyOff(), "on: the count again");
        assertTrue(List.of(Service.PASSTHROUGH).contains("DO_NOT_TRACK"), "service install passes DO_NOT_TRACK on to the service");
    }

    @Test
    void aLibraryUnderAServiceANodeTheSourceTreeAndUpdatesOffMakeNoCheckAtAll() throws Exception {
        // the two defects of 0.8.7: the check behind the pages ignored a run from the source tree and updates turned off
        VersionStandIns.running("0.8.8 (source tree)"); VersionStandIns.service();
        now.set(day(0)); Version.latestCached(); VersionStandIns.settle(); Version.checkIfDue(); VersionStandIns.atTheEnd(2_000);
        assertNull(Version.latest(), "nor by hand");
        assertEquals(0, sites.site.size() + sites.github.size(), "a run from the source tree asks nothing");
        VersionStandIns.running("0.8.8");
        Config.set("RESEARCHZOSHO_UPDATE", "off"); Config.invalidate();   // as every library under an account service is started
        now.set(day(1)); Version.latestCached(); VersionStandIns.settle(); Version.checkIfDue(); VersionStandIns.atTheEnd(2_000);
        assertEquals(0, sites.site.size(), "updates off: the pages, status and the nightly road ask nothing");
        assertTrue(InstallCount.statusLine().startsWith("install count: none from here: updates are off"), InstallCount.statusLine());
        assertEquals("0.8.8", Version.latest(), "a person who asks by hand is answered");
        assertEquals(line("0.8.8", null, null), sites.site.get(0), "without the id");
        Config.set("RESEARCHZOSHO_UPDATE", ""); Config.invalidate();
        Version.noChecksHere("a library under an account service, which checks for it");
        now.set(day(3)); Version.latestCached(); VersionStandIns.settle(); Version.checkIfDue();
        Version.noChecksHere("a node of an account service, which checks for it");
        now.set(day(4)); Version.latestCached(); VersionStandIns.settle(); Version.checkIfDue();
        assertEquals(1, sites.site.size(), "a library's own process and a node make no check");
        assertFalse(Files.exists(idFile()), "and never make an id");
        Version.noChecksHere(null);
        Config.set(AccountService.SERVICE, "http://192.0.2.2:4649"); Config.invalidate();
        now.set(day(5)); Version.checkIfDue();
        assertEquals(1, sites.site.size(), "a machine that names the service and is not it (a node's machine): none");
        Config.set(AccountService.SETTING, "on"); Config.invalidate();
        String service = checkOn(6);
        assertEquals(line("0.8.8", id(), "install"), service, "the account service itself checks, with the one id");
        assertFalse(Hosted.ownSetting(InstallCount.SETTING), "an account's settings page does not list install_count");
    }

    // ── the notice, read by a person ───────────────────────────────────────────────────────────────────────────────

    @Test
    void theNoticeIsWrittenOnTheTerminalOnlyAndNeverBeforeTheCommandThatTurnsTheCountOff() throws Exception {
        InstallCount.atStart(new String[]{"status"});
        assertEquals(List.of(), said, "not at a terminal: nothing said, nothing written down");
        assertFalse(InstallCount.told());
        InstallCount.TERMINAL = () -> true;
        InstallCount.atStart(new String[]{"--version"});
        assertEquals(List.of(), said, "a command whose output a script reads: the notice waits");
        InstallCount.atStart(new String[]{"settings", "set", "install_count", "off"});
        assertEquals(List.of(), said, "the command that sets the count: nothing said before it");
        assertFalse(InstallCount.told(), "and nothing written down");
        InstallCount.atStart(new String[]{"status"});
        assertEquals(1, said.size());
        assertTrue(said.get(0).startsWith(InstallCount.notice() + "\nWhat is kept, and for how long: https://researchzosho.org/privacy.html"), said.get(0));
        InstallCount.atStart(new String[]{"status"});
        assertEquals(1, said.size(), "once");
        assertTrue(Files.readString(Config.home().resolve("install-count")).contains(" terminal\n"));
        try { assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(Config.home().resolve("install-count"))), "owner-only, as install-id"); }
        catch (UnsupportedOperationException notPosix) { }
    }

    /** The program's own test of a terminal: a console, and where the Java has it, Console.isTerminal. Both branches. */
    public static final class Console22 { private final boolean t; public Console22(boolean t) { this.t = t; } public boolean isTerminal() { return t; } }

    @Test
    void aTerminalIsAConsoleThatSaysItIsOne() throws Exception {
        Method m = Console22.class.getMethod("isTerminal");
        assertFalse(Interaction.terminal(null, m), "no console: no terminal");
        assertTrue(Interaction.terminal(new Console22(true), m), "Java 22 and later: the console says it is a terminal");
        assertFalse(Interaction.terminal(new Console22(false), m), "Java 22 and later: a console over a pipe is not a terminal");
        assertTrue(Interaction.terminal(new Object(), null), "Java 21: a console exists only for a terminal");
    }

    @Test
    void theOffCommandWorksOnAFreshInstallWithNoLibraryAndShowsNoNotice() throws Exception {
        InstallCount.TERMINAL = () -> true;
        PrintStream realOut = System.out, realErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int rc, rcUpdate, rcStatus;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(out, true, StandardCharsets.UTF_8));
            rc = Main.run(new String[]{"settings", "set", "install_count", "off"});
            Config.invalidate();
            rcUpdate = LibrarianCli.run(new String[]{"librarian", "settings", "set", "update", "off"}, "http://127.0.0.1:9", "a model");
            Config.invalidate();
            rcStatus = LibrarianCli.run(new String[]{"librarian", "status"}, "http://127.0.0.1:9", "a model");
        } finally { System.setOut(realOut); System.setErr(realErr); }
        String text = out.toString(StandardCharsets.UTF_8);
        assertFalse(Files.isDirectory(home.resolve("researchzosho-library")), "the instrument: there is no library");
        assertEquals(0, rc, text);
        assertEquals(0, rcUpdate, text);
        assertEquals(0, rcStatus, text);
        assertEquals("install_count is off", InstallCount.whyOff());
        assertNotNull(Version.whyNoCheck());
        assertEquals(List.of(), said, "no notice before it");
        assertFalse(InstallCount.told(), "and not written down as read");
        assertTrue(text.contains("install count: none from here: updates are off"), "status reads it back with no library: " + text);
        Config.set("RESEARCHZOSHO_UPDATE", ""); Config.invalidate();
        Version.checkIfDue();
        assertEquals(List.of(line("0.8.8", null, null)), sites.site, "set before the first check: no id goes");
        assertFalse(Files.exists(idFile()), "and none is ever made");
    }

    @Test
    void theBandIsForThePersonWhoKeepsTheLibraryAndIsReadOnlyByItsButton(@TempDir Path lib) throws Exception {
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        Patrons.set(store, "did:key:writer", "a writer", Patrons.Level.write);
        Patrons.Patron writer = new Patrons.Patron("did:key:writer", "a writer", "web");
        assertTrue(Patrons.mayWrite(store, writer), "the instrument: the writer may write");
        assertFalse(Pages.page(store, writer, "Keep", "", 0, null).contains("role=\"note\""), "not to a writer let in");
        assertFalse(Pages.page(store, Patrons.Patron.WEB, "Keep", "", 0, null).contains("role=\"note\""), "not to someone in the browser");
        String shown = Pages.page(store, Patrons.Patron.OWNER_WEB, "Keep", "", 2, null);   // a page that reloads itself in two seconds
        assertTrue(shown.contains("<div class=\"notice\" role=\"note\"><p>ResearchZosho checks researchzosho.org"), "the band, to the person");
        assertTrue(shown.contains("action=\"/install-count\"") && shown.contains(">I have read this</button>"), "with its button");
        assertFalse(InstallCount.told(), "a page made, even one that reloads, does not put the band away");
        // over the pages themselves: the person signs in on their own computer; someone in the browser does not
        WebAccess.OVERRIDE = true; WebAccess.LOCAL_OVERRIDE = true;
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            String base = "http://127.0.0.1:" + URI.create(d.url()).getPort();
            String page = c.send(HttpRequest.newBuilder(URI.create(base + "/keep")).build(), HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(page.contains("action=\"/install-count\""), "the keeper's own computer: the band");
            // the sign-in on for this computer too (web local signin): a browser that has not signed in is someone in the browser. With the
            // pages open, a browser on this computer counts as the person, as everywhere on the pages (0.8.11: PersonNoticeTest)
            WebAccess.LOCAL_OVERRIDE = false;
            HttpResponse<String> refused = c.send(HttpRequest.newBuilder(URI.create(base + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=read&back=%2Fkeep")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, refused.statusCode(), refused.body());
            assertFalse(InstallCount.told(), "someone in the browser cannot put the person's band away");
            WebAccess.LOCAL_OVERRIDE = true;
            // a form posted from a page of another site is refused before it is read, as every form of the pages (OwnPage): no page a
            // person merely visits can write the notice down as read
            for (String[] from : new String[][]{{"Sec-Fetch-Site", "cross-site"}, {"Origin", "https://another.example"}, {"Referer", "https://another.example/page"}}) {
                HttpResponse<String> foreign = c.send(HttpRequest.newBuilder(URI.create(base + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded").header(from[0], from[1])
                        .POST(HttpRequest.BodyPublishers.ofString("op=read&back=%2Fkeep")).build(), HttpResponse.BodyHandlers.ofString());
                assertTrue(foreign.statusCode() >= 400 && foreign.body().contains(OwnPage.REFUSED), from[0] + ": " + foreign.statusCode() + " " + foreign.body());
                assertFalse(InstallCount.told(), "a form from another site (" + from[0] + ") put nothing away");
            }
            HttpResponse<String> pressed = c.send(HttpRequest.newBuilder(URI.create(base + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=read&back=%2Fkeep")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(303, pressed.statusCode(), pressed.body());
            assertTrue(InstallCount.told(), "pressed by the person: the band is put away");
            assertTrue(Files.readString(Config.home().resolve("install-count")).contains(" pages\n"));
            assertFalse(c.send(HttpRequest.newBuilder(URI.create(base + "/keep")).build(), HttpResponse.BodyHandlers.ofString()).body().contains("action=\"/install-count\""), "and gone");
        } finally { d.stop(); }
    }

    /** researchzosho mcp, the stdio server an agent host starts: long-lived, it checks in the background as a service does, with the id; no notice. */
    @Test
    void theStdioMcpServerChecksInTheBackgroundAndSendsTheIdWithNoNotice() throws Exception {
        InstallCount.TERMINAL = () -> true;
        InstallCount.atStart(new String[]{"mcp"});
        assertEquals(List.of(), said, "no notice before the stdio server, even at a terminal");
        InstallCount.atStart(new String[]{"mcp", "list"});
        assertEquals(1, said.size(), "while mcp list, a person's command, says it");
        Files.delete(Config.home().resolve("install-count")); InstallCount.forget();
        InputStream realIn = System.in; PrintStream realOut = System.out, realErr = System.err;
        try {
            System.setIn(new ByteArrayInputStream(new byte[0])); System.setOut(new PrintStream(new ByteArrayOutputStream())); System.setErr(new PrintStream(new ByteArrayOutputStream()));
            LibrarianCli.run(new String[]{"librarian", "mcp"}, "http://127.0.0.1:9", "a model");   // the server, to the end of its host's input
        } finally { System.setIn(realIn); System.setOut(realOut); System.setErr(realErr); }
        assertTrue(VersionStandIns.inTheBackground(), "the stdio server checks in the background");
        now.set(day(0));
        Version.latestCached();   // what library_help asks
        VersionStandIns.settle();
        assertEquals(List.of(line("0.8.8", id(), "install")), sites.site, "the day's check carries the id: an install used only through an agent host is counted");
        assertFalse(InstallCount.told(), "and no notice was shown by it");
        VersionStandIns.restart(); InstallCount.forget(); InstallCount.servesMcp();   // a second host's server the same day
        now.set(day(0) + HOUR);
        Version.latestCached(); VersionStandIns.settle();
        assertEquals(1, sites.site.size(), "none again the same day");
        now.set(day(1));
        Version.latestCached(); VersionStandIns.settle();
        assertEquals(1, sites.withId(), "the next day's check: no second id, it was accepted");
    }

    @Test
    void theImagesStartLinesSayTheNoticeOnceAndHoldNothingBack() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        InstallCount.atServiceStart(new PrintStream(out, true, StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).strip().startsWith("install count: on. The id made for this install has not been sent yet; it goes with the next check."), out.toString());
        assertFalse(InstallCount.told(), "a service elsewhere says the line only, not the notice");
        assertEquals("install", lastWhy(checkOn(0)), "and its first check carries the id, notice or not");
        env.put(InstallCount.IMAGE_MARK, "image");
        out.reset();
        InstallCount.atServiceStart(new PrintStream(out, true, StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("  " + InstallCount.notice() + System.lineSeparator()), out.toString());
        assertTrue(InstallCount.told());
        out.reset();
        InstallCount.atServiceStart(new PrintStream(out, true, StandardCharsets.UTF_8));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains(InstallCount.notice()), "the notice once, not at every start");
        assertNull(lastWhy(checkOn(1)), "the id went with the first check already, before the image said anything");
        assertTrue(InstallCount.statusLine().startsWith("install count: on. The id made for this install was last sent on 2026-03-02, with 0.8.8."), InstallCount.statusLine());
    }

    @Test
    void aTimeSentThatLiesAheadOfTheClockCountsAsNotSent() {
        InstallCount.Record r = new InstallCount.Record("2026-03-01T10:00:00Z terminal", "00112233445566778899aabbccddeeff", "0.8.8", day(40), "install", 0, null);
        assertEquals("month", InstallCount.owed(r, "00112233445566778899aabbccddeeff", "0.8.8", day(10)), "sent in the future: the clock was wrong");
        assertNull(InstallCount.owed(r, "00112233445566778899aabbccddeeff", "0.8.8", day(41)));
    }

    /** Pinned whole: every request carries the notice's words (v, os, arch, and on the three occasions id and why), and nothing else. */
    @Test
    void everyRequestIsTheVersionTheSystemAndTheIdAndNothingElse(@TempDir Path lib) throws Exception {
        LibraryStore store = new LibraryStore(lib.resolve("a plain library")); store.init();
        Config.set("RESEARCHZOSHO_DRIVE", "http://192.0.2.10:8080"); Config.set("RESEARCHZOSHO_API_KEY", "plainwordkey"); Config.set("RESEARCHZOSHO_MODEL", "plainwordmodel");
        Config.set(AccountService.SETTING, "on"); Config.set(AccountService.ADDRESS, "https://plainword.example"); Config.invalidate();
        sites.githubTag = "v0.8.8";
        checkOn(0);
        sites.siteStatus = 503; checkOn(1); sites.siteStatus = 200;
        checkOn(2);
        Version.latest();
        Pattern site = Pattern.compile("GET /v1/latest\\?v=0\\.8\\.8&os=(linux|macos|windows|other)&arch=(x64|arm64|other)(&id=[0-9a-f]{32}&why=(install|update|month))? HTTP/1\\.1");
        assertEquals(4, sites.site.size());
        for (int i = 0; i < sites.site.size(); i++) {
            assertTrue(site.matcher(sites.site.get(i)).matches(), sites.site.get(i));
            assertEquals(Map.of("host", sites.host(), "user-agent", "ResearchZosho/0.8.8"), sites.siteHeaders.get(i), "the headers, whole");
        }
        assertTrue(sites.site.get(0).contains("&id="), "the instrument: an id went");
        assertFalse(sites.site.get(3).contains("&id="), "by hand: never the id");
        assertEquals(1, sites.github.size());
        assertEquals("GET /repos/Wyrdsekai/researchzosho/releases/latest HTTP/1.1", sites.github.get(0));
        Map<String, String> g = new TreeMap<>(sites.githubHeaders.get(0));
        g.keySet().removeAll(List.of("connection", "upgrade", "http2-settings"));   // the client's own offer of HTTP/2 on a plain connection, the same for everyone
        assertEquals(Map.of("host", sites.host(), "user-agent", "ResearchZosho/0.8.8", "accept", "application/vnd.github+json"), g);
        String all = String.join("\n", sites.site) + sites.siteHeaders + sites.github + sites.githubHeaders;
        for (String no : new String[]{"plainword", "192.0.2.10", "a plain library", store.identity().id(), home.toString()}) assertFalse(all.contains(no), "nothing of a library, an account or a setting: " + no);
    }

    @Test
    void theSitesAnswerIsReadStrictlyAndTheSystemIsNamedInFewWords() {
        assertEquals("0.8.8", VersionStandIns.parse("{\"latest\":\"0.8.8\"}"));
        assertEquals("0.8.8", VersionStandIns.parse(" { \"latest\" : \"0.8.8\" }\n"));
        for (String bad : new String[]{"", "{}", "{\"latest\":\"0.8\"}", "{\"latest\":\"v0.8.8\"}", "{\"latest\":\"0.8.8\",\"x\":1}", "<html>{\"latest\":\"0.8.8\"}</html>", "{\"latest\":\"0.8.8-rc1\"}"})
            assertNull(VersionStandIns.parse(bad), bad);
        assertEquals("linux", VersionStandIns.os("Linux")); assertEquals("macos", VersionStandIns.os("Mac OS X")); assertEquals("windows", VersionStandIns.os("Windows 11"));
        assertEquals("other", VersionStandIns.os("FreeBSD"));
        assertEquals("x64", VersionStandIns.arch("amd64")); assertEquals("x64", VersionStandIns.arch("x86_64")); assertEquals("arm64", VersionStandIns.arch("aarch64"));
        assertEquals("other", VersionStandIns.arch("riscv64"));
        assertEquals("0.9.0", VersionStandIns.newest("0.8.10", "0.9.0")); assertEquals("0.8.10", VersionStandIns.newest("0.8.10", "0.8.9"));
        assertEquals("0.8.9", VersionStandIns.newest(null, "0.8.9")); assertNull(VersionStandIns.newest(null, "dev (from the source tree)"));
    }
}
