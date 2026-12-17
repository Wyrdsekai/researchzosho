package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The project's message is fetched by one GET right after the site answered the day's check (and after a check by hand), and that GET
 * carries nothing about the install: its bytes are read here as they arrive, on a raw socket. Updates off, a run of the source tree, a
 * process that makes no check, and a check only GitHub answered make none. A 404, a site that is slow or sends a byte at a time, and an
 * answer larger than 8 KB leave no message, and the check is written down whatever the message's request does, never later than its own
 * limit. Second tier: a raw socket, and a stand-in that waits.
 */
class ProjectNoticeFetchTest {

    static final long DAY = 24L * 3600 * 1000;

    /** A stand-in for researchzosho.org and GitHub on one loopback port, at the level of bytes: what each request was, exactly. */
    static final class RawSite implements AutoCloseable {
        final ServerSocket server;
        final List<String> requests = new CopyOnWriteArrayList<>();
        volatile String latest = "{\"latest\":\"0.8.12\"}";
        volatile int latestStatus = 200, noticeStatus = 200;
        volatile byte[] notice = "{}".getBytes(StandardCharsets.UTF_8);
        /** How the notice's answer comes: whole, after a wait, or a byte at a time. */
        volatile long noticeWaitMs = 0;
        volatile boolean trickle = false;

        RawSite() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofPlatform().daemon().start(() -> {
                while (!server.isClosed()) {
                    try { Socket s = server.accept(); Thread.ofVirtual().start(() -> answer(s)); } catch (IOException closed) { return; }
                }
            });
        }

        String base() { return "http://127.0.0.1:" + server.getLocalPort(); }
        List<String> to(String path) { return requests.stream().filter(r -> r.startsWith("GET " + path)).toList(); }

        private void answer(Socket s) {
            try (s) {
                InputStream in = s.getInputStream();
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                int b, n = 0;
                while ((b = in.read()) >= 0) { head.write(b); if (b == '\r' || b == '\n') { if (++n == 4) break; } else n = 0; }
                String h = head.toString(StandardCharsets.ISO_8859_1);
                requests.add(h);
                OutputStream o = s.getOutputStream();
                if (h.startsWith("GET /v1/notice")) {
                    if (noticeWaitMs > 0) Thread.sleep(noticeWaitMs);
                    if (trickle) {
                        o.write(("HTTP/1.1 200 OK\r\nContent-Length: 4000\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII)); o.flush();
                        for (int i = 0; i < 4000; i++) { o.write(' '); o.flush(); Thread.sleep(100); }
                        return;
                    }
                    send(o, noticeStatus, noticeStatus == 200 ? notice : "not here".getBytes(StandardCharsets.UTF_8));
                } else if (h.startsWith("GET /v1/latest")) send(o, latestStatus, latest.getBytes(StandardCharsets.UTF_8));
                else send(o, 200, "{\"tag_name\":\"v0.8.12\"}".getBytes(StandardCharsets.UTF_8));
            } catch (IOException | InterruptedException gone) { }
        }

        private static void send(OutputStream o, int status, byte[] body) throws IOException {
            o.write(("HTTP/1.1 " + status + " X\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            o.write(body);
            o.flush();
        }

        @Override public void close() throws IOException { server.close(); }
    }

    @TempDir Path home;
    String realHome;
    RawSite site;
    KeyPair pair;
    final AtomicLong now = new AtomicLong(Instant.parse("2027-01-01T10:00:00Z").toEpochMilli());

    @BeforeEach
    void setUp() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        InstallCount.forget();
        site = new RawSite();
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ProjectNotice.KEY = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        ProjectNotice.NOW = now::get;
        byte[] m = ProjectNoticeTest.message().toString().getBytes(StandardCharsets.UTF_8);
        site.notice = ProjectNoticeTest.file(m, ProjectNoticeTest.sign(pair.getPrivate(), ProjectNotice.PROGRAM, m));
        VersionStandIns.use("0.8.11", now::get, site.base() + "/v1/latest", site.base() + "/repos/Wyrdsekai/researchzosho/releases/latest");
    }

    @AfterEach
    void tearDown() throws Exception {
        VersionStandIns.settle();
        VersionStandIns.reset();
        ProjectNotice.KEY = ProjectNotice.PUBLIC_KEY;
        ProjectNotice.NOW = System::currentTimeMillis;
        ProjectNotice.MOST_MS = 10_000;
        Config.set("RESEARCHZOSHO_UPDATE", "");
        InstallCount.forget();
        site.close();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    @Test
    void oneRequestRightAfterTheSiteAnsweredCarryingNothingAboutTheInstall() throws Exception {
        assertEquals("0.8.12", Version.checkIfDue());
        VersionStandIns.settle();
        List<String> notices = site.to("/v1/notice");
        assertEquals(1, notices.size(), site.requests.toString());
        String expected = "GET /v1/notice HTTP/1.1\r\nHost: 127.0.0.1:" + site.server.getLocalPort() + "\r\nUser-Agent: ResearchZosho\r\n\r\n";
        assertEquals(expected, notices.get(0), "the request, byte for byte: no query, no version, no id, no cookie");
        assertTrue(site.requests.indexOf(notices.get(0)) > site.requests.indexOf(site.to("/v1/latest").get(0)), "after the check");
        assertTrue(site.to("/v1/latest").get(0).contains("&id="), "the instrument: the day's check itself carried the id, as it does at install");
        assertEquals("2027-01-a", ProjectNotice.kept().id(), "the message is kept");
        now.addAndGet(3_600_000);
        Version.checkIfDue();
        VersionStandIns.settle();
        assertEquals(1, site.to("/v1/notice").size(), "the check is not due again the same day: nor is the message asked again");
        now.addAndGet(DAY);
        Version.checkIfDue();
        VersionStandIns.settle();
        assertEquals(2, site.to("/v1/notice").size(), "the next day's check: once more");
    }

    @Test
    void aCheckByHandAsksForItTooAndWaitsForIt() throws Exception {
        assertEquals("0.8.12", Version.latest());
        assertEquals(1, site.to("/v1/notice").size(), "researchzosho update: the check by hand, and the message after it");
        assertNotNull(ProjectNotice.kept(), "waited for: there when the command reads it");
    }

    @Test
    void updatesOffTheSourceTreeAProcessThatMakesNoCheckAndAnAnswerOnlyGitHubGaveAskNothing() throws Exception {
        Config.set("RESEARCHZOSHO_UPDATE", "off"); Config.invalidate();
        Version.checkIfDue();
        assertEquals(0, site.requests.size(), "updates off: no check");
        Version.latest();   // a check by hand with updates off still asks for the version, as before; never for the message
        VersionStandIns.settle();
        assertEquals(0, site.to("/v1/notice").size(), "updates off: no request for the message");
        Config.set("RESEARCHZOSHO_UPDATE", ""); Config.invalidate();
        int before = site.requests.size();
        VersionStandIns.running("0.8.11 (source tree)");
        VersionStandIns.restart();
        Version.checkIfDue();
        VersionStandIns.settle();
        assertEquals(before, site.requests.size(), "a run of the source tree: no request at all");
        VersionStandIns.running("0.8.11");
        Version.noChecksHere("a library under an account service, which checks for it");
        Version.checkIfDue();
        VersionStandIns.settle();
        Version.noChecksHere(null);
        assertEquals(0, site.to("/v1/notice").size(), "a library under an account service: none");
        site.latestStatus = 500;   // the site does not answer: GitHub does
        VersionStandIns.restart();
        Files.deleteIfExists(Config.home().resolve("version-check"));
        Files.deleteIfExists(Config.home().resolve("latest-version.txt"));
        assertEquals("0.8.12", Version.checkIfDue(), "the instrument: GitHub answered the check");
        VersionStandIns.settle();
        assertEquals(0, site.to("/v1/notice").size(), "the message is asked only after the site itself answered");
    }

    @Test
    void a404LeavesNoMessageAndTakesDownTheOneKept() throws Exception {
        ProjectNotice.answered(200, site.notice);
        assertNotNull(ProjectNotice.kept(), "the instrument: one was kept");
        site.noticeStatus = 404;
        Version.checkIfDue();
        VersionStandIns.settle();
        assertEquals(1, site.to("/v1/notice").size());
        assertNull(ProjectNotice.kept(), "taken down");
        assertFalse(Files.exists(ProjectNotice.file()));
        Map<String, String> state = VersionStandIns.state();
        assertTrue(state.getOrDefault("failed", "").isEmpty() && !state.getOrDefault("asked", "").isEmpty(), "the check answered, as before: " + state);
    }

    @Test
    void anAnswerOver8KbIsNoMessage() throws Exception {
        String json = new String(site.notice, StandardCharsets.UTF_8);
        site.notice = (json.substring(0, json.length() - 1) + " ".repeat(ProjectNotice.MOST_BYTES) + "}").getBytes(StandardCharsets.UTF_8);
        Version.checkIfDue();
        VersionStandIns.settle();
        assertEquals(1, site.to("/v1/notice").size());
        assertNull(ProjectNotice.kept());
    }

    @Test
    void aSlowSiteNeverMakesTheCommandWaitLongerNorTheCheckFailAndABodyThatTricklesIsCutOff() throws Exception {
        site.noticeWaitMs = 4_000;   // longer than a command's two seconds
        long began = System.nanoTime();
        VersionStandIns.atTheEnd(2_000);
        long took = (System.nanoTime() - began) / 1_000_000;
        assertTrue(took < 2_600, "the command's own limit, as before: " + took + " ms");
        Map<String, String> state = VersionStandIns.state();
        assertTrue(state.getOrDefault("failed", "").isEmpty() && !state.getOrDefault("asked", "").isEmpty(), "the check is written down as answered: " + state);
        assertEquals("0.8.12", Files.readString(Config.home().resolve("latest-version.txt")).strip(), "and what it found");
        VersionStandIns.settle();   // a program that lives on (a service, an MCP server) gets it when it comes
        assertNotNull(ProjectNotice.kept(), "the slow answer, kept once it came");
        site.noticeWaitMs = 0;
        site.trickle = true;
        ProjectNotice.MOST_MS = 1_000;
        began = System.nanoTime();
        ProjectNotice.fetch(Version.noticeAddress());
        took = (System.nanoTime() - began) / 1_000_000;
        assertTrue(took < 3_000, "a body that comes a byte at a time is cut off: " + took + " ms");
        assertNull(ProjectNotice.kept(), "and is no message");
    }
}
