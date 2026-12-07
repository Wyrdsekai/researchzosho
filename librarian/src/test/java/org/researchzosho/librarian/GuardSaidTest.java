package org.researchzosho.librarian;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.PageGuard;
import org.researchzosho.librarian.Helpers.Helper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the three commands say of the guard model: `researchzosho status` (its guard line), `researchzosho model` (its line "guard:") and
 * `researchzosho helpers status` (its line "the guard model:"), each scene asserted for all three together. The library's model on
 * another machine is a made-up server whose list a stand-in gives ({@link GuardFound#LIST}); the helpers machine a stand-in answer
 * ({@link Helpers#SERVES}), or a server of the test's own on the loopback where its health is read; this machine's model server is a
 * folder in a scratch home, and nothing is asked of a real one.
 */
class GuardSaidTest {
    static final String OTHER = "http://model-box.example:8211", HELPERS_AT = "http://helpers-box.example:8217";

    @TempDir Path tmp;
    String realHome;
    final List<HttpServer> servers = new ArrayList<>();
    final Function<String, ModelServer.Served> realList = GuardFound.LIST;
    final Predicate<String> realAnother = GuardFound.ANOTHER_MACHINE;
    final Function<String, Map<String, String>> realServes = Helpers.SERVES;
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final Predicate<String> realHealth = ModelServer.health;
    Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    /** What each made-up model server lists; a server not in it does not answer. */
    final Map<String, List<String>> lists = new ConcurrentHashMap<>();
    /** What the helpers machine at {@link #HELPERS_AT} says it serves; null: it does not answer. */
    volatile Map<String, String> helpersSay = null;

    @BeforeEach void scratch() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        GuardFound.forget(); Helpers.forget();
        Path sys = Files.createDirectories(tmp.resolve("sys"));
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        // this machine: Linux, every command answers nothing, its proxy does not answer (nothing is asked of a real one)
        ModelServer.os = ModelServer.Os.linux;
        ModelServer.runner = cmd -> new ModelServer.Result(0, "");
        ModelServer.health = base -> false;
        GuardFound.LIST = base -> { List<String> ids = lists.get(base); return ids == null ? null : new ModelServer.Served(ids, null); };
        GuardFound.ANOTHER_MACHINE = base -> base.equals(OTHER);
        Helpers.SERVES = base -> base.equals(HELPERS_AT) ? helpersSay : realServes.apply(base);
        // the other helpers off: the guard's line is the one read here, and no other helper is asked anything
        for (Helper h : Helper.values()) if (h != Helper.GUARD) Config.set(h.setting, "off");
        Config.invalidate();
    }

    @AfterEach void back() {
        for (HttpServer s : servers) s.stop(0);
        System.setProperty("user.home", realHome);
        Config.invalidate();
        GuardFound.LIST = realList; GuardFound.ANOTHER_MACHINE = realAnother; Helpers.SERVES = realServes;
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.health = realHealth;
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        GuardFound.forget(); Helpers.forget();
    }

    /** What the three commands print of the guard: status's line ("" for none), model's line (null when it has none), helpers status's line. */
    record Said(String status, String model, String helpers) { }

    Said said() {
        GuardFound.forget(); Helpers.forget();   // each command is a program of its own: it knows nothing of the one before
        String status = LibrarianCli.guardStatus();
        GuardFound.forget(); Helpers.forget();
        String model = null;
        for (String l : ModelServer.status().split("\n")) if (l.startsWith("  guard: ")) model = l.substring("  guard: ".length());
        GuardFound.forget(); Helpers.forget();
        String helpers = null;
        for (String l : HelpersCli.statusSaid().split("\n")) if (l.startsWith("  the guard model: ")) helpers = l.substring("  the guard model: ".length());
        return new Said(status, model, helpers);
    }

    static void set(String key, String value) throws IOException { Config.set(key, value); Config.invalidate(); }

    /** This machine's model server: its model, the guard beside it or not, and what was recorded of the guard. */
    void ownServer(boolean guard, String recorded) throws IOException {
        Path dir = Files.createDirectories(ModelServer.dir());
        Files.writeString(dir.resolve("config.yaml"), "models:\n  \"qwen3.8-27b\":\n    cmd: x\n    ttl: 600\n" + (guard ? "  \"guard\":\n    cmd: g\n    ttl: 300\ngroups:\n" + ModelServer.guardGroup() : ""));
        Files.writeString(dir.resolve("plan.properties"), "name=qwen3.8-27b\nfile=/home/user/models/qwen3.8-27b.gguf\nctx=65536\nparallel=2\n");
        if (recorded != null) Files.writeString(dir.resolve(ModelServer.GUARD_STATE), "guard=" + recorded + "\nguard_tried=2026-12-01\n");
    }

    /** `model install --guard`: the guard alone on this machine's card. */
    void guardOnly() throws IOException {
        Path dir = Files.createDirectories(ModelServer.dir());
        Files.writeString(dir.resolve("config.yaml"), "models:\n  \"guard\":\n    cmd: g\n    ttl: 300\ngroups:\n" + ModelServer.guardGroup());
        Files.writeString(dir.resolve("plan.properties"), "guard_only=true\ngpus=all\nshare=false\n");
        Files.writeString(dir.resolve(ModelServer.GUARD_STATE), "guard=proven\nguard_tried=2026-12-01\n");
    }

    /** A server of the test's own on the loopback: {@code /health} answers {@code health}, and any path under it ending in /health answers as llama.cpp's. */
    String server(String health) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            try (x) {
                String path = x.getRequestURI().getPath();
                byte[] b = (path.equals("/health") && health != null ? health : path.endsWith("/health") ? "{\"status\":\"ok\"}" : "{}").getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, b.length);
                try (OutputStream o = x.getResponseBody()) { o.write(b); }
            }
        });
        s.start();
        servers.add(s);
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    // ---- the lines that do not change: each pinned as dev 05db44a5 printed it ----

    @Test
    void aLibraryWithItsOwnModelServerAndAGuardBesideItSaysWhatItSaidBefore() throws Exception {
        ownServer(true, "proven");
        set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        assertEquals(new Said("Pages are screened first by the guard model beside the model, at " + ModelServer.URL + ".",
                "Qwen3Guard beside the model at " + ModelServer.URL + ", model name \"guard\": it reads each page first, so the model is asked fewer questions (tried on 2026-12-01)",
                "on this machine"), said());
    }

    @Test
    void aHostedModelWithAGuardOnlyInstallSaysWhatItSaidBefore() throws Exception {
        guardOnly();
        set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1");
        assertEquals(new Said("Pages are screened first by the guard model on this machine's card, at " + ModelServer.URL + ".",
                "Qwen3Guard alone on this machine's card at " + ModelServer.URL + ", model name \"guard\": it reads each page first, so the model is asked fewer questions (tried on 2026-12-01)",
                "on this machine"), said());
    }

    @Test
    void pageGuardDriveOffSaysWhatItSaidBefore() throws Exception {
        ownServer(false, null);
        set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        set(PageGuard.DRIVE, "off");
        assertEquals(new Said("The guard model is off (page_guard_drive off), so the model checks every page alone.",
                "off (page_guard_drive off): the model checks each page alone",
                "off (RESEARCHZOSHO_PAGE_GUARD_DRIVE=off)"), said());
    }

    @Test
    void bothSettingsSetSayWhatTheySaidBefore() throws Exception {
        String guard = server(null);
        set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1");
        set(PageGuard.DRIVE, guard); set(PageGuard.MODEL, "guard-small");
        assertEquals(new Said("Pages are screened first by a guard model: the model guard-small at " + guard + ".", null, "at " + guard + " (answering)"), said());
    }

    @Test
    void theLibrarysOwnModelServerWithNoRoomSaysWhatItSaidBeforeInStatusAndModel() throws Exception {
        ownServer(false, "no-room");
        set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        Said s = said();
        assertEquals("No guard model: the card has no room for it beside the model, so the model checks every page alone.", s.status());
        assertEquals("none: the card has no room beside the model for it (about 2.3 GB), so the model checks each page alone", s.model());
    }

    @Test
    void aGuardTheHelpersMachineSaysItServesIsFoundThereAsBefore() throws Exception {
        String helpers = server("{\"version\":\"9.9.9\",\"helpers\":{\"guard\":\"answering\"}}");
        lists.put(OTHER, List.of("qwen3.8-27b", "embed"));
        set("RESEARCHZOSHO_DRIVE", OTHER + "/v1");
        set(Helpers.HELPERS, helpers);
        Said s = said();
        assertEquals("Pages are screened first by the guard model the helpers machine serves, at " + helpers + "/guard.", s.status());
        assertNull(s.model(), "no model server on this machine: model says nothing of a guard");
        assertEquals("at " + helpers + "/guard (answering)", s.helpers());
    }

    // ---- the scenes of 2026-12-04: a laptop whose library's model and helpers are on another machine, and whose own model server
    // (there for its embeddings) recorded that its card has no room for the guard ----

    void laptop() throws IOException {
        ownServer(false, "no-room");
        set(Helpers.LOCAL, "off");
        set("RESEARCHZOSHO_DRIVE", OTHER + "/v1");
        set(Helpers.HELPERS, HELPERS_AT);
    }

    static final String NO_ROOM_HERE = "This machine's own model server has none: its card has no room for it beside its model.";
    static final String MODEL_NO_ROOM_HERE = "none on this machine's model server: its card has no room beside its model for it (about 2.3 GB); ";

    /** A: the guard beside the model on the other machine. Until 2026-12-04 model said "…, so the model checks each page alone", and helpers status "not run here, and no address names it". */
    @Test
    void aGuardBesideTheModelOnAnotherMachineIsSaidSoByAllThree() throws Exception {
        laptop();
        lists.put(OTHER, List.of("qwen3.8-27b", "embed", "guard"));
        helpersSay = serves("metricx", "answering");
        assertEquals(new Said("Pages are screened first by the guard model beside the model, at " + OTHER + ".",
                MODEL_NO_ROOM_HERE + "the library's pages are screened by the guard beside its model at " + OTHER,
                "beside the model at " + OTHER), said());
    }

    /** B: neither the model's machine nor the helpers machine answers. Until 2026-12-04 status said the helpers machine served the guard. */
    @Test
    void whenNeitherMachineAnswersNoGuardIsClaimedAndWhatIsNotKnownIsSaidSo() throws Exception {
        laptop();
        String silent = "the model server at " + OTHER + " and the helpers machine at " + HELPERS_AT + " do not answer, so whether either serves one is not known";
        assertEquals(new Said("No guard model is in use now: " + silent + ". " + NO_ROOM_HERE,
                MODEL_NO_ROOM_HERE + "the library uses no guard model now: " + silent,
                "none in use now: " + silent), said());
        assertNull(GuardFound.findNow(null), "and a run finds none");
        // one of the two silent: that one is named
        lists.put(OTHER, List.of("qwen3.8-27b"));
        assertEquals("No guard model is in use now: the helpers machine at " + HELPERS_AT + " does not answer, so whether it serves one is not known. " + NO_ROOM_HERE, said().status());
        lists.clear(); helpersSay = serves("metricx", "answering");
        assertEquals("none in use now: the model server at " + OTHER + " does not answer, so whether it serves one is not known", said().helpers());
    }

    /** C: the helpers machine answers and says it serves the guard: found there, as before; model now says so of the library's pages. */
    @Test
    void aGuardTheHelpersMachineListsIsSaidByAllThree() throws Exception {
        laptop();
        String helpers = server("{\"version\":\"9.9.9\",\"helpers\":{\"metricx\":\"answering\",\"guard\":\"answering\"}}");
        set(Helpers.HELPERS, helpers);
        lists.put(OTHER, List.of("qwen3.8-27b", "embed"));
        assertEquals(new Said("Pages are screened first by the guard model the helpers machine serves, at " + helpers + "/guard.",
                MODEL_NO_ROOM_HERE + "the library's pages are screened by the guard the helpers machine serves, at " + helpers + "/guard",
                "at " + helpers + "/guard (answering)"), said());
    }

    /** D: both machines answer and neither serves one. Until 2026-12-04 status gave this machine's card as the reason. */
    @Test
    void whenBothMachinesAnswerAndServeNoneTheReasonIsTheLibrarysAndThisMachinesFollowsAsSuch() throws Exception {
        laptop();
        lists.put(OTHER, List.of("qwen3.8-27b", "embed"));
        helpersSay = serves("metricx", "answering");
        Said d = new Said("No guard model: the model server at " + OTHER + " serves none, so the model checks every page alone. " + NO_ROOM_HERE,
                MODEL_NO_ROOM_HERE + "the library's model server at " + OTHER + " serves none, so its model checks each page alone",
                "none: the model server at " + OTHER + " serves none");
        assertEquals(d, said());
        // a helpers machine that lists the guard as not set up there serves none: the same
        helpersSay = serves("metricx", "answering", "guard", HelperServer.NOT_SET_UP);
        assertEquals(d, said());
    }

    /** E: the library's model is this machine's model server, whose card has no room: status and model as before; helpers status says the same reason. */
    @Test
    void theLibrarysOwnModelServerWithNoRoomIsTheReasonInAllThree() throws Exception {
        ownServer(false, "no-room");
        set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        assertEquals(new Said("No guard model: the card has no room for it beside the model, so the model checks every page alone.",
                "none: the card has no room beside the model for it (about 2.3 GB), so the model checks each page alone",
                "none: the card has no room for it beside the model"), said());
        // the helpers machine does not answer: none is in use, and whether it serves one is not known; this machine's reason follows as its own
        set(Helpers.HELPERS, HELPERS_AT);
        Said s = said();
        assertEquals("No guard model is in use now: the helpers machine at " + HELPERS_AT + " does not answer, so whether it serves one is not known. " + NO_ROOM_HERE, s.status());
        assertEquals("none: the card has no room beside the model for it (about 2.3 GB), so the model checks each page alone", s.model());
        // taken out again: its day and the command that says why
        Files.writeString(ModelServer.dir().resolve(ModelServer.GUARD_STATE), "guard=taken-out\nguard_reason=the guard model did not answer as it should\nguard_tried=2026-12-02\n");
        set(Helpers.HELPERS, "");
        assertEquals(new Said("No guard model: it was tried beside the model on 2026-12-02 and taken out again; researchzosho model status says why.",
                "none: it was tried on 2026-12-02 and taken out again, because the guard model did not answer as it should; researchzosho model install tries again",
                "none: it was tried beside the model on 2026-12-02 and taken out again (researchzosho model status says why)"), said());
    }

    /** With local_helpers off, a guard beside the model on this machine is not said to be "not run here". */
    @Test
    void aGuardOnThisMachineIsOnThisMachineWhateverLocalHelpersSays() throws Exception {
        ownServer(true, "proven");
        set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        set(Helpers.LOCAL, "off");
        assertEquals("on this machine", said().helpers());
        // a guard here that the library does not use: the settings name another
        String other = server(null);
        set(PageGuard.DRIVE, other); set(PageGuard.MODEL, "guard-small");
        assertEquals("Qwen3Guard beside the model at " + ModelServer.URL + ", model name \"guard\" (tried on 2026-12-01); the library's pages are screened by the guard model guard-small at " + other + ", which page_guard_drive and page_guard_model name", said().model());
    }

    /** A hosted model, and this machine's own model server with no room: no reason of the library's, and this machine's said as this machine's. */
    @Test
    void aHostedModelIsNotGivenThisMachinesCardAsItsReason() throws Exception {
        ownServer(false, "no-room");
        set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1");
        assertEquals(new Said("No guard model, so the model checks every page alone. " + NO_ROOM_HERE,
                MODEL_NO_ROOM_HERE + "the library uses no guard model, so its model checks each page alone", "none"), said());
        // half a setting: the library's reason, and nothing is looked for
        set(PageGuard.DRIVE, "http://guard-box.example:8082");
        assertEquals(new Said("No guard model: page_guard_drive names a server, but page_guard_model names no model on it, so the model checks every page alone.",
                MODEL_NO_ROOM_HERE + "the library uses none: page_guard_drive names a server, but page_guard_model names no model on it, so its model checks each page alone",
                "none: page_guard_drive names a server, but page_guard_model names no model on it"), said());
    }

    /**
     * The run's side of the first fault: a helpers machine that does not answer, or answers without the guard, gives no guard, and no page's
     * question goes to it. A guard found there that stops answering later rests a minute, as before, and the next look finds none.
     */
    @Test
    void aRunFindsAGuardOnTheHelpersMachineOnlyWhenItListsOneAndOneThatGoesSilentRests() throws Exception {
        String drive = "https://openrouter.ai/api/v1";
        set("RESEARCHZOSHO_DRIVE", drive);
        set(Helpers.HELPERS, HELPERS_AT);
        assertNull(PageGuard.configuredNow(drive), "does not answer: none");
        helpersSay = serves("metricx", "answering", "guard", HelperServer.NOT_SET_UP);
        GuardFound.forget();
        assertNull(PageGuard.configuredNow(drive), "lists it as not set up there: none");
        // one that lists it, found by a run's look in the background
        String helpers = server("{\"version\":\"9.9.9\",\"helpers\":{\"guard\":\"answering\"}}");
        set(Helpers.HELPERS, helpers);
        long[] clock = {1_000_000};
        GuardFound.NOW = () -> clock[0]; PageGuard.CLOCK = () -> clock[0];
        try {
            GuardFound.forget(); Helpers.forget(); PageGuard.forgetRests();
            assertNull(PageGuard.configured(drive), "a run never waits on the look");
            assertTrue(GuardFound.settle(Duration.ofSeconds(60)), "the look ended on its own bounds");
            PageGuard g = PageGuard.configured(drive);
            assertEquals(helpers + "/guard", g.client().baseUrl());
            // it stops answering: the page goes to the large model, and the guard rests a minute with no request
            for (HttpServer s : servers) s.stop(0);
            servers.clear();
            assertEquals(PageGuard.NO_ANSWER, g.screen("Harbour works", "The quay was rebuilt in stone.").read());
            clock[0] += PageGuard.REST_MS - 1;
            assertEquals(PageGuard.RESTING_NOW, g.screen("Harbour works", "The quay was rebuilt in stone.").read());
            // five minutes on, the next look finds the machine silent: none
            clock[0] += GuardFound.KEPT_MS;
            Helpers.forgetLooks();
            assertNotNull(PageGuard.configured(drive), "the last look's answer stands while the next one is made");
            assertTrue(GuardFound.settle(Duration.ofSeconds(60)));
            assertNull(PageGuard.configured(drive), "a machine that does not answer is no guard");
        } finally { GuardFound.NOW = System::currentTimeMillis; PageGuard.CLOCK = System::currentTimeMillis; PageGuard.forgetRests(); }
    }

    static Map<String, String> serves(String... nameAndLine) { Map<String, String> m = new LinkedHashMap<>(); for (int i = 0; i + 1 < nameAndLine.length; i += 2) m.put(nameAndLine[i], nameAndLine[i + 1]); return m; }
}
