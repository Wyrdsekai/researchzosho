package org.researchzosho.librarian;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The check in programs that end (0.8.8), each a program of its own that ends as the command line does: a short command starts nothing and
 * writes nothing; status's check at its end is bounded, and when its limit passes with no answer that is a check that failed, written down
 * before the program ends, so a slow site is not asked again by each command; its id is not tried again within the day; a program killed in
 * the middle of a check writes nothing (it cannot), and holds off no other.
 */
class InstallCountProcessTest {

    static final long MIN = 60_000L, HOUR = 60 * MIN, DAY = 24 * HOUR;
    static final long T0 = Instant.parse("2026-03-02T10:00:00Z").toEpochMilli();

    @TempDir Path home;
    String realHome;
    HttpServer server;
    final List<String> site = new CopyOnWriteArrayList<>();
    volatile long delayMs = 0;
    volatile CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(0);
    final AtomicLong now = new AtomicLong(T0);

    @BeforeEach
    void setUp() throws IOException {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        InstallCount.forget();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/v1/latest", x -> {
            site.add(x.getRequestURI().toString());
            arrived.countDown();
            try { release.await(delayMs, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            byte[] b = "{\"latest\":\"0.8.8\"}".getBytes(StandardCharsets.UTF_8);
            try { x.sendResponseHeaders(200, b.length); try (OutputStream o = x.getResponseBody()) { o.write(b); } } catch (IOException gone) { }
        });
        server.createContext("/repos/Wyrdsekai/researchzosho/releases/latest", x -> { x.sendResponseHeaders(403, -1); x.close(); });
        server.start();
        VersionStandIns.use("0.8.8", now::get, site(), github());
        InstallCount.NOW = now::get;
        now.set(T0);   // a fresh install: its first check carries the id, notice or not
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        server.stop(0);
        VersionStandIns.reset();
        InstallCount.NOW = System::currentTimeMillis;
        InstallCount.forget();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    String site() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/latest"; }
    String github() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/repos/Wyrdsekai/researchzosho/releases/latest"; }

    Process child(long at, String mode, String ms) throws IOException {
        String jvm = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(jvm, "-Duser.home=" + home, "-Xmx128m", "-cp", System.getProperty("java.class.path"), InstallCountChild.class.getName(),
                home.toString(), site(), github(), String.valueOf(at), mode, ms).redirectErrorStream(true).start();
    }

    int run(long at, String mode, String ms) throws Exception {
        Process p = child(at, mode, ms);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "the program ended");
        String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), said);
        return p.exitValue();
    }

    String check() throws IOException { Path f = Config.home().resolve("version-check"); return Files.exists(f) ? Files.readString(f) : ""; }
    long ids() { return site.stream().filter(s -> s.contains("&id=")).count(); }

    /** The reader's probe 3, as a test: short commands, hour after hour, and a site slower than the command. */
    /** The command's limit where the site is slower than it: long enough for a program just started on a busy machine to have asked (half a second was not). */
    static final String LIMIT = "5000";

    @Test
    void aCommandThatEndsSoonStartsNothingAndACheckItsLimitCutOffIsACheckThatFailed() throws Exception {
        run(T0, "short", "0");
        assertEquals(List.of(), site, "status's update line reads the cache and starts no check");
        assertFalse(check().contains("asked = 2"), "and writes no mark");
        delayMs = 30_000; arrived = new CountDownLatch(1); release = new CountDownLatch(1);   // the site answers after the command has ended
        run(T0 + HOUR, "end", LIMIT);
        assertTrue(arrived.await(30, TimeUnit.SECONDS));
        assertEquals(1, site.size());
        assertEquals(1, ids(), "the day's id went with it");
        assertTrue(check().contains("asked = " + Instant.ofEpochMilli(T0 + HOUR)) && check().contains("failed = " + Instant.ofEpochMilli(T0 + HOUR)),
                "no answer within the command's limit is a check that failed, written down before the command ends: " + check());
        release.countDown(); delayMs = 0;
        run(T0 + 2 * HOUR, "end", "20000");
        assertEquals(2, site.size(), "the next program's check, after the back-off of an hour");
        assertEquals(1, ids(), "without the id: it was tried today");
        assertTrue(check().contains("asked = " + Instant.ofEpochMilli(T0 + 2 * HOUR)), "a check that ended is written down");
        run(T0 + 3 * HOUR, "end", "20000");
        assertEquals(2, site.size(), "and holds off the rest of the day");
        run(T0 + 2 * HOUR + DAY + MIN, "end", "20000");
        assertEquals(3, site.size());
        assertEquals(2, ids(), "a day after it was tried, the id again");
    }

    /** The main session's probe 7, as a test: a site slower than status's limit, three commands a minute apart. */
    @Test
    void aSlowSiteGetsOneRequestNotOneFromEveryCommand() throws Exception {
        delayMs = 60_000; arrived = new CountDownLatch(1); release = new CountDownLatch(1);
        for (int i = 0; i < 3; i++) run(T0 + 25 * HOUR + i * MIN, "end", LIMIT);
        assertTrue(arrived.await(30, TimeUnit.SECONDS));
        assertEquals(1, site.size(), "three commands a minute apart, the site slower than their limit: one request");
        assertTrue(check().contains("failed = " + Instant.ofEpochMilli(T0 + 25 * HOUR)), check());
        release.countDown(); delayMs = 0;
        run(T0 + 26 * HOUR - MIN, "end", "20000");
        assertEquals(1, site.size(), "none before the back-off has passed");
        run(T0 + 26 * HOUR, "end", "20000");
        assertEquals(2, site.size(), "the next, after the back-off");
        assertTrue(check().contains("asked = " + Instant.ofEpochMilli(T0 + 26 * HOUR)) && check().contains("failed = \n"), "answered: the failure forgotten");
    }

    /** A host that starts the stdio MCP server twice at the same moment (two sessions opened together): one check, not two. */
    @Test
    void twoServersStartedAtOnceMakeOneCheck() throws Exception {
        delayMs = 1_500; arrived = new CountDownLatch(1); release = new CountDownLatch(1);   // a check takes a second and a half: the two overlap
        Process a = child(T0, "own", "5000"), b = child(T0, "own", "5000");
        for (Process p : List.of(a, b)) {
            assertTrue(p.waitFor(120, TimeUnit.SECONDS), "the program ended");
            assertEquals(0, p.exitValue(), new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(1, site.size(), "two servers at one time: one check " + site);
        assertEquals(1, ids());
        assertTrue(check().contains("asked = " + Instant.ofEpochMilli(T0)), check());
        run(T0 + HOUR, "own", "3000");
        assertEquals(1, site.size(), "a third an hour later: none, the file holds the day");
    }

    @Test
    void aProgramKilledInTheMiddleOfACheckLeavesNoMarkAndItsIdWaitsADay() throws Exception {
        delayMs = 120_000; arrived = new CountDownLatch(1); release = new CountDownLatch(1);
        Process p = child(T0, "check", "0");
        assertTrue(arrived.await(60, TimeUnit.SECONDS), "the check reached the site");
        p.destroyForcibly();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        release.countDown(); delayMs = 0;
        assertEquals(1, ids(), "its request carried the id");
        assertFalse(check().contains("asked = 2"), "a check that did not end wrote nothing");
        VersionStandIns.restart();
        Version.checkIfDue();   // another process, at the same moment
        assertEquals(2, site.size(), "is not held off");
        assertEquals(1, ids(), "and sends no second id the same day");
    }
}
