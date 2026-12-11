package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.WebSearchTool;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The suite never asks the model at the box's default address. The test task offers every test a drive at a closed port
 * ({@code RESEARCHZOSHO_DRIVE_DEFAULT=http://localhost:2}, read only when nothing else sets one), so a test that sets no drive gets
 * "nothing answers" on every box, as on a CI runner (a 9B on the Mac mini read a fixture book for one test and judged a short
 * question for another, 2026-10-11). An offer and not a line in the scratch home's config, because the tests swap user.home for
 * homes of their own; an offer and not RESEARCHZOSHO_DRIVE itself, because the tests set their stub drives through the config
 * file, which the environment outranks; and localhost, not 127.0.0.1, because the fetcher refuses the drive's host as one of the
 * library's own services and the fixtures are served at 127.0.0.1 (39 failures when a pin at 127.0.0.1 was tried).
 */
class SuiteHomeTest {

    /** The variables the librarian's test task sets itself (build.gradle.kts). */
    static final Set<String> PINNED = Set.of("RESEARCHZOSHO_CTX", "RESEARCHZOSHO_EMBED", "RESEARCHZOSHO_RERANK", "RESEARCHZOSHO_ENRICH", "RESEARCHZOSHO_DRIVE_DEFAULT",
            "RESEARCHZOSHO_FALLBACK_SEARCH_DEFAULT", "RESEARCHZOSHO_HOME", "RESEARCHZOSHO_AWS_CLI");

    /**
     * Nothing of the shell's own settings reaches a test. The program reads every RESEARCHZOSHO_ and CODEZAIKU_ variable before any
     * settings file, and RESEARCHZOSHO_CONFIG names that file itself, which the tests read and write: the test task takes them all out and
     * sets the ones it pins; a RESEARCHZOSHO_TEST_ variable, a test's own, goes through. The build sets one variable of each kind before it
     * takes them out, as a shell would have: the one of the program's kind is gone, and the test's own is there. Names only are shown.
     * And HOME, by which a program a test starts that is not Java (git, a shell, the aws command line) finds its home, is the scratch home.
     */
    @Test
    void theShellsOwnSettingsDoNotReachATest() {
        assumeTrue(System.getenv("RESEARCHZOSHO_DRIVE_DEFAULT") != null, "under the Gradle test task");
        assertNull(System.getenv("RESEARCHZOSHO_FROM_THE_SHELL"), "a variable of the shell of the program's kind reached the test");
        assertEquals("suite-sentinel", System.getenv("RESEARCHZOSHO_TEST_FROM_THE_SHELL"), "a test's own variable goes through, and the build set both");
        assertNull(System.getenv("RESEARCHZOSHO_CONFIG"), "the settings file is not named from outside");
        Path home = Path.of(System.getProperty("user.home")), scratch = home.getFileName().toString().startsWith("fork-") ? home.getParent() : home;
        assertTrue(Config.userConfigPath().startsWith(scratch), "the settings file a test reads and writes is its scratch home's: " + Config.userConfigPath());
        List<String> reached = new ArrayList<>();
        for (String k : System.getenv().keySet()) {
            String n = k.toUpperCase(Locale.ROOT);
            if ((n.startsWith("RESEARCHZOSHO_") || n.startsWith("CODEZAIKU_")) && !n.startsWith("RESEARCHZOSHO_TEST_") && !PINNED.contains(k)) reached.add(k);
        }
        reached.sort(null);
        assertEquals(List.of(), reached, "variables of the shell that reach a test");
        assertNotNull(System.getenv("HOME"), "a program a test starts is given a home");
        assertEquals(scratch, Path.of(System.getenv("HOME")), "a program a test starts finds the scratch home by HOME, not the developer's");
    }

    /**
     * The settings file for every user of the machine (/etc/researchzosho/config) is read whenever the home's own file is not there, which
     * is every test's until it sets something: on a machine where the program is installed for everyone, every test read that machine's
     * settings. The test task names a folder of the suite's scratch home in the place of /etc, and nothing is in it; the program reads the
     * machine's file where that folder says, shown here with a folder of this test's own, and only while the home has no file of its own.
     */
    @Test
    void theTestTaskKeepsTheMachinesOwnSettingsFileOut(@TempDir Path tmp) throws Exception {
        assumeTrue(System.getenv("RESEARCHZOSHO_DRIVE_DEFAULT") != null, "under the Gradle test task");
        String etc = System.getProperty("researchzosho.etc");
        assertNotNull(etc, "the test task names the folder in the place of /etc");
        Path home = Path.of(System.getProperty("user.home")), scratch = home.getFileName().toString().startsWith("fork-") ? home.getParent() : home;
        assertTrue(Path.of(etc).startsWith(scratch), "a folder of the suite's scratch home, not this machine's /etc: " + etc);
        assertEquals(Path.of(etc, "researchzosho", "config"), Config.systemConfigPath());
        assertFalse(Files.exists(Config.systemConfigPath()), "and nothing is in it");
        assertTrue(ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-Dresearchzosho.etc=" + etc), "given on the command line, which a library process a test starts is given too");
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());   // a home with no settings file
        System.setProperty("researchzosho.etc", tmp.resolve("etc").toString());
        Config.invalidate();
        try {
            Path machine = tmp.resolve("etc").resolve("researchzosho").resolve("config");
            Files.createDirectories(machine.getParent());
            Files.writeString(machine, "suite.canary = the machine's\nsuite.other = the machine's too\n");
            Config.invalidate();
            assertEquals("the machine's", Config.get("RESEARCHZOSHO_SUITE_CANARY"), "with no file of the home's, the machine's file is read where the property says");
            assertEquals(machine, Config.source());
            Config.set("suite.canary", "the home's");
            assertEquals("the home's", Config.get("RESEARCHZOSHO_SUITE_CANARY"));
            assertNull(Config.get("RESEARCHZOSHO_SUITE_OTHER"), "once the home has a file, nothing of the machine's is read");
        } finally {
            System.setProperty("user.home", realHome);
            System.setProperty("researchzosho.etc", etc);
            Config.invalidate();
        }
    }

    @Test
    void theTestTaskOffersAClosedPortAsTheDrive(@TempDir Path tmp) throws Exception {
        String offered = System.getenv("RESEARCHZOSHO_DRIVE_DEFAULT");
        assumeTrue(offered != null, "under the Gradle test task");
        assertEquals("http://localhost:2", offered);
        assertEquals("localhost", URI.create(offered).getHost(), "localhost, not 127.0.0.1: the fetcher refuses the drive's host as one of the library's own services, and the fixtures are served at 127.0.0.1");
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());   // a home with no settings at all
        Config.invalidate();
        try {
            assertEquals("http://localhost:2", Config.get("RESEARCHZOSHO_DRIVE"), "offered when nothing is set");
            assertNull(Config.stored("RESEARCHZOSHO_DRIVE"), "written nowhere");
            assertEquals("http://localhost:2", Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8200"), "the box's default address is never the fallback");
            assertTrue(Fetch.ownServiceHosts().contains("localhost") && !Fetch.ownServiceHosts().contains("127.0.0.1"), Fetch.ownServiceHosts().toString());
            String why = Fetch.refusal(URI.create("http://127.0.0.1:65000/fixture"));
            assertFalse(why != null && why.contains("own services"), "a fixture served at 127.0.0.1 is not refused as the drive's host: " + why);
            Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:9");
            assertEquals("http://127.0.0.1:9", Config.get("RESEARCHZOSHO_DRIVE"), "a test's own setting wins over the offer");
        } finally {
            System.setProperty("user.home", realHome);
            Config.invalidate();
        }
    }

    @Test
    void theTestTaskKeepsTheWebSearchOffTheNetwork(@TempDir Path tmp) throws Exception {
        assumeTrue(System.getenv("RESEARCHZOSHO_DRIVE_DEFAULT") != null, "under the Gradle test task");
        assertEquals("http://localhost:2", System.getProperty("researchzosho.searxng"), "the default search address is a closed port, not this machine's SearXNG");
        assertEquals("off", System.getenv("RESEARCHZOSHO_FALLBACK_SEARCH_DEFAULT"), "the fallback that asks Wikipedia is offered as off");
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());   // a home with no settings at all
        Config.invalidate();
        try {
            assertFalse(WebSearchTool.searxConfigured(), "the closed port is not a SearXNG of the library's own");
            assertEquals("http://localhost:2", WebSearchTool.defaultEndpoint());
            Help.forgetLooks(); Help.webSearch(); Help.settleLooks();   // the look at the search engine, made off the ask, has ended
            assertTrue(Help.webSearch().contains("No SearXNG answers searches at http://localhost:2"), "the help's line on web search asks the same address, not this machine's own: " + Help.webSearch());
            assertFalse(WebSearchTool.fallbackOn(), "off when a test sets nothing");
            Config.set("RESEARCHZOSHO_FALLBACK_SEARCH", "on");
            assertTrue(WebSearchTool.fallbackOn(), "a test's own setting wins over the offer");
        } finally {
            System.setProperty("user.home", realHome);
            Config.invalidate();
        }
    }

    @Test
    void aDaemonKeepsTheDriveItStartedWithUntilTheSettingMoves(@TempDir Path tmp) throws Exception {
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        try {
            LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
            LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:9", "stub", -1);
            try {
                assertEquals("http://127.0.0.1:9", d.driveNow(), "a test's stub, or an address given on the command line, is not swapped for the offer or the config's");
                Config.set("RESEARCHZOSHO_DRIVE", "http://elsewhere:8211");   // `model use` while the service runs
                assertEquals("http://elsewhere:8211", d.driveNow(), "the setting moved: the daemon follows it");
                Config.set("RESEARCHZOSHO_DRIVE", "");
                assertEquals("http://127.0.0.1:9", d.driveNow(), "unset again: the one it started with");
            } finally { d.stop(); }
        } finally {
            System.setProperty("user.home", realHome);
            Config.invalidate();
        }
    }
}
