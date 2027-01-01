package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Single-user ResearchZosho ↔ CodeZaiku integration: launcher auto-detection and codezaiku setting,
 * built-in codezaiku MCP preset with strict read/analyze-only allowlist, $0 static architectural map
 * enrichment on repo surveys, $0 repo_map and repo_impact research tools, preflight-gated deep
 * analysis / Focus Lenses / clean-room rebuild specs with shelving, chat confirmation, CLI verbs,
 * and hosted/non-keeper/phone/OwnFolders security boundaries.
 */
class CodeZaikuIntegrationTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir Path tmp;
    private String oldHome;
    private Supplier<List<String>> oldLauncher;
    private CodeZaiku.Invoker oldInvoker;
    private CodeZaiku.CliRunner oldCliRunner;
    private CodeZaiku.JobRunner oldJobRunner;

    @BeforeEach
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        oldLauncher = CodeZaiku.LAUNCHER;
        oldInvoker = CodeZaiku.INVOKER;
        oldCliRunner = CodeZaiku.CLI_RUNNER;
        oldJobRunner = CodeZaiku.JOB_RUNNER;
    }

    @AfterEach
    void tearDown() {
        CodeZaiku.LAUNCHER = oldLauncher;
        CodeZaiku.INVOKER = oldInvoker;
        CodeZaiku.CLI_RUNNER = oldCliRunner;
        CodeZaiku.JOB_RUNNER = oldJobRunner;
        System.setProperty("user.home", oldHome);
        Config.invalidate();
    }

    private LibraryStore freshLib() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        return store;
    }

    private Path sampleRepo(String name) throws Exception {
        Path dir = tmp.resolve("repos").resolve(name);
        Files.createDirectories(dir.resolve("src"));
        Files.writeString(dir.resolve("README.md"), "# " + name + "\n\nA small tool for parsing logs and summarizing metrics.\n");
        Files.writeString(dir.resolve("src/Main.java"), "class Main { public static void main(String[] args) {} }\n");
        return dir;
    }

    private static ObjectNode personArgs(String op) {
        ObjectNode a = M.createObjectNode().put("op", op);
        a.putObject("patron").put("did", "person").put("name", "").put("runtime", "cli");
        return a;
    }

    @Test
    void detectionHonorsSettingLocalHelpersAndHostedBoundaries() throws Exception {
        assertFalse(CodeZaiku.available(), "suite disables host auto-detection by default");
        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");
        assertTrue(CodeZaiku.available());
        assertEquals(List.of("/usr/local/bin/codezaiku", "mcp"), CodeZaiku.mcpCommand());

        // Setting codezaiku=off disables integration cleanly
        Config.set(CodeZaiku.SETTING, "off");
        assertFalse(CodeZaiku.available());
        assertTrue(CodeZaiku.mcpCommand().isEmpty());
        Config.set(CodeZaiku.SETTING, "auto");
        assertTrue(CodeZaiku.available());

        // local_helpers=off disables integration
        Config.set(Helpers.LOCAL, "off");
        assertFalse(CodeZaiku.available());
        Config.set(Helpers.LOCAL, "on");
        assertTrue(CodeZaiku.available());

        // Hosted multi-account mode disables integration
        LibraryStore store = freshLib();
        Hosted.begin(store);
        try {
            assertFalse(CodeZaiku.available());
        } finally {
            Hosted.end(store);
        }
    }

    @Test
    void codezaikuMcpPresetAndOnlyReadsAllowlistBlockMutatingAndRecursiveTools() throws Exception {
        McpServers.Preset p = McpServers.preset("codezaiku");
        assertNotNull(p);
        assertTrue(p.stdio());
        assertTrue(p.keySetting().isEmpty());

        McpServers.Server s = new McpServers.Server();
        s.name = "codezaiku";
        s.transport = "stdio";
        s.preset = "codezaiku";
        s.serverInfo = "codezaiku 0.5.0";

        for (String ok : List.of("query_repo_map", "impact_of", "analyze_products", "show_conventions", "job_status")) {
            McpClient.Tool tool = new McpClient.Tool(ok, ok, "CodeZaiku tool", M.createObjectNode(), M.createObjectNode());
            assertEquals("", McpSources.offBecause(s, tool), "expected strictly $0 read-only tool allowed: " + ok);
        }
        for (String blocked : List.of("analyze", "analyze_spec", "code", "fix", "explore_and_fix", "secure", "investigate", "record_convention", "research", "research_memory", "ask", "review")) {
            McpClient.Tool tool = new McpClient.Tool(blocked, blocked, "CodeZaiku tool", M.createObjectNode(), M.createObjectNode());
            assertFalse(McpSources.offBecause(s, tool).isEmpty(), "spend-capable/mutating/agent/recursive tool must stay off research tables: " + blocked);
        }

        // Manual server without preset still enforces ONLY_READS via serverInfo="codezaiku ..."
        McpServers.Server manual = new McpServers.Server();
        manual.name = "cz";
        manual.transport = "stdio";
        manual.serverInfo = "codezaiku 0.5.0";
        assertFalse(McpSources.offBecause(manual, new McpClient.Tool("code", "", "Run coding familiar", M.createObjectNode(), M.createObjectNode())).isEmpty());
        assertEquals("", McpSources.offBecause(manual, new McpClient.Tool("query_repo_map", "", "Query map", M.createObjectNode(), M.createObjectNode())));

        // /keep shows Add CodeZaiku button only when CodeZaiku is available
        LibraryStore store = freshLib();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + d.port();
        try {
            CodeZaiku.LAUNCHER = List::of;
            String without = http.send(HttpRequest.newBuilder(URI.create(base + "/keep")).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            assertFalse(without.contains(">Add CodeZaiku</button>"), "hidden when CodeZaiku is not installed");

            CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");
            String with = http.send(HttpRequest.newBuilder(URI.create(base + "/keep")).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(with.contains(">Add CodeZaiku</button>"), "shown when CodeZaiku is installed: " + with);
        } finally {
            d.stop();
        }
    }

    @Test
    void repoSurveyEnrichesWithStaticArchitecturalMapAndFallsBackGracefully() throws Exception {
        LibraryStore store = freshLib();
        Path repo = sampleRepo("alpha-service");
        LibraryProtocol p = new LibraryProtocol(store);

        // With CodeZaiku available: $0 static map appended and recorded in facts
        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");
        List<String> called = new ArrayList<>();
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> {
            called.add(tool + ":" + args.path("depth").asText(args.path("mode").asText("")));
            if (tool.equals("analyze")) return new CodeZaiku.CallResult("Static scan complete: 2 files, 1 module.", false);
            if (tool.equals("query_repo_map")) return new CodeZaiku.CallResult("Modules:\n- src (1 file, entry: Main.java)\nHotspots: none", false);
            return new CodeZaiku.CallResult("", false);
        };
        ObjectNode res = p.repo(personArgs("survey").put("path", repo.toString()));
        assertEquals("true", res.path("facts").path("codezaiku_map").asText());
        assertEquals(List.of("analyze:static", "query_repo_map:parts"), called);
        Path rawFile = store.rawDir().resolve(res.path("raw").asText());
        String shelved = Files.readString(rawFile, StandardCharsets.UTF_8);
        assertTrue(shelved.contains("## Architectural map (CodeZaiku static analysis)"), shelved);
        assertTrue(shelved.contains("- src (1 file, entry: Main.java)"), shelved);

        // When CodeZaiku fails, survey still completes cleanly without codezaiku_map
        Path repo2 = sampleRepo("beta-service");
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> new CodeZaiku.CallResult("boom", true);
        ObjectNode res2 = p.repo(personArgs("survey").put("path", repo2.toString()));
        assertEquals("beta-service", res2.path("name").asText());
        assertTrue(res2.path("facts").path("codezaiku_map").asText("").isEmpty());
    }

    @Test
    void researchMapAndImpactToolsBootstrapStaticMapFenceOutputAndStayConfined() throws Exception {
        LibraryStore store = freshLib();
        Path repoDir = store.rawDir().resolve("repos").resolve("demoapp");
        Files.createDirectories(repoDir.resolve("src"));
        Files.writeString(repoDir.resolve("src/App.java"), "class App {}\n");

        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");
        AtomicInteger mapCalls = new AtomicInteger();
        AtomicInteger scanCalls = new AtomicInteger();
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> {
            if (tool.equals("query_repo_map") && mapCalls.getAndIncrement() == 0) {
                return new CodeZaiku.CallResult("No saved analysis map for project. Run `codezaiku analyze` first.", true);
            }
            if (tool.equals("analyze")) {
                scanCalls.incrementAndGet();
                return new CodeZaiku.CallResult("Static scan done.", false);
            }
            if (tool.equals("query_repo_map")) {
                return new CodeZaiku.CallResult("Parts: core (1 file). Dependency path: core -> util.", false);
            }
            if (tool.equals("impact_of")) {
                return new CodeZaiku.CallResult("Blast radius for " + args.path("target").asText() + ": 3 dependents.", false);
            }
            return new CodeZaiku.CallResult("unexpected", true);
        };

        CodeZaikuTools.MapTool mapTool = new CodeZaikuTools.MapTool(store, List.of("demoapp"));
        String mapOut = mapTool.execute(M.createObjectNode().put("mode", "parts"));
        assertEquals(1, scanCalls.get(), "missing saved map should trigger one $0 static bootstrap");
        assertTrue(mapOut.contains("<<<REPO MAP "), mapOut);
        assertTrue(mapOut.contains("Parts: core (1 file)"), mapOut);
        assertTrue(mapOut.contains("codezaiku://map/demoapp/parts-"), mapOut);

        // Confinement: requesting an unoffered repo is refused
        String denied = mapTool.execute(M.createObjectNode().put("repo", "other-repo").put("mode", "parts"));
        assertTrue(denied.startsWith("ERROR:"), denied);

        CodeZaikuTools.ImpactTool impactTool = new CodeZaikuTools.ImpactTool(store, List.of("demoapp"));
        String impactOut = impactTool.execute(M.createObjectNode().put("target", "src/App.java"));
        assertTrue(impactOut.contains("<<<REPO IMPACT "), impactOut);
        assertTrue(impactOut.contains("Blast radius for src/App.java: 3 dependents."), impactOut);
        assertTrue(impactOut.contains("codezaiku://impact/demoapp/"), impactOut);
    }

    @Test
    void staticAnalyzeAndSpecShelveOutputAndLlmAnalyzeEnforcesPreflightGateAndChatConfirmation() throws Exception {
        LibraryStore store = freshLib();
        Path repo = sampleRepo("gamma-app");
        LibraryProtocol p = new LibraryProtocol(store);
        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");

        // 1. $0 static analyze and $0 static rebuild spec run immediately and shelve files + draft claims
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> {
            if (args.path("preflightOnly").asBoolean(false)) {
                return new CodeZaiku.CallResult("Preflight: 12 files, 2 shards, estimated cost $0.08 (~2 min)", false);
            }
            if (tool.equals("analyze_spec")) {
                Path outDir = Path.of(args.path("out").asText());
                Files.createDirectories(outDir.resolve("milestones"));
                Files.writeString(outDir.resolve("REBUILD_SPEC.md"), "# Rebuild Spec\n\nRoutes: GET /health\n");
                Files.writeString(outDir.resolve("milestones/M01-core.md"), "# Milestone 1\n\nBuild core HTTP server.\n");
                return new CodeZaiku.CallResult("Wrote REBUILD_SPEC.md", false);
            }
            if (tool.equals("analyze")) {
                Path outFile = Path.of(args.path("out").asText());
                Files.writeString(outFile, "# Architecture Briefing\n\n## Modules\n- core: main entry point.\n");
                return new CodeZaiku.CallResult("Wrote BRIEFING.md\n14 LLM calls · 12,400 prompt + 2,100 completion tokens · $0.42", false);
            }
            return new CodeZaiku.CallResult("ok", false);
        };

        ObjectNode staticRes = p.repo(personArgs("analyze").put("path", repo.toString()));
        assertTrue(staticRes.path("locator").asText().startsWith("codezaiku://analyze/gamma-app/"), staticRes.toString());
        assertFalse(staticRes.path("claim_id").asText().isEmpty(), staticRes.toString());
        assertNotNull(store.finding(staticRes.path("claim_id").asText()));

        ObjectNode specRes = p.repo(personArgs("spec").put("path", repo.toString()).put("depth", "static"));
        assertTrue(specRes.path("locator").asText().startsWith("codezaiku://spec/gamma-app/"), specRes.toString());
        assertTrue(specRes.path("text").asText().contains("Milestone 1"), specRes.toString());

        // 2. LLM-backed analyze without approve_spend returns $0 preflight and queues NO job
        ObjectNode pre = p.repo(personArgs("analyze").put("path", repo.toString()).put("depth", "standard").put("focus", "security"));
        assertTrue(pre.path("needs_approval").asBoolean(), pre.toString());
        assertTrue(pre.path("preflight").asText().contains("$0.08"), pre.toString());
        assertFalse(pre.has("job_id"), "unapproved LLM analyze must never queue a job");

        // 3. GoAhead NEVER auto-runs LLM-backed analyze or spec
        assertEquals(GoAhead.Kind.NEVER, GoAhead.kind("library_survey", M.createObjectNode().put("op", "analyze").put("depth", "standard")));
        assertEquals(GoAhead.Kind.NEVER, GoAhead.kind("library_repo", M.createObjectNode().put("op", "analyze").put("focus", "security")));
        assertEquals(GoAhead.Kind.NEVER, GoAhead.kind("library_survey", M.createObjectNode().put("op", "spec").put("depth", "standard")));
        assertEquals(GoAhead.Kind.WORK, GoAhead.kind("library_survey", M.createObjectNode().put("op", "analyze").put("depth", "static")));

        // 4. Chat flow: op=map runs immediately (fenced), LLM op=analyze holds for yes with $0 preflight estimate, yes queues + watches + runs job
        List<ArrayNode> seen = new ArrayList<>();
        Researcher.Drive drive = LibrarianChatTest.scripted(List.of(
                LibrarianChatTest.tool("library_survey", "{\"op\":\"map\",\"path\":\"" + repo.toString().replace("\\", "\\\\") + "\"}"),
                LibrarianChatTest.tool("library_survey", "{\"op\":\"analyze\",\"path\":\"" + repo.toString().replace("\\", "\\\\") + "\",\"depth\":\"standard\",\"focus\":\"security\"}"),
                LibrarianChatTest.say("I checked the map. Confirm below to run the security lens.")), seen);
        Librarian.Session s = Librarian.Session.open(store);
        Librarian lib = new Librarian(store, drive, Librarian.person(), s);
        String first = lib.say("deeply analyze " + repo + " for security");
        assertFalse(s.pending().isEmpty(), "LLM analyze must wait for explicit yes");
        assertTrue(first.contains("$0.08"), "confirmation prompt must show $0 preflight estimate: " + first);
        assertTrue(first.contains("$5.00"), "confirmation prompt must clearly state default $5.00 spend cap: " + first);

        // Verify map result passed to the chat LLM was fenced as <<<CODEZAIKU ...>>>
        boolean sawFenced = false;
        for (ArrayNode call : seen) {
            for (JsonNode m : call) {
                if ("tool".equals(m.path("role").asText()) && m.path("content").asText("").contains("<<<CODEZAIKU ")) sawFenced = true;
            }
        }
        assertTrue(sawFenced, "CodeZaiku tool outputs passed to the chat model must be fenced");

        String confirmed = lib.say("yes");
        assertTrue(confirmed.contains("J-"), confirmed);
        assertEquals(1, s.watched().size(), "chat must watch the codezaiku-analyze job");
        String jobId = s.watched().get(0);

        // Execute the queued background job and check shelving + Session.told
        Jobs jobs = new Jobs(store, j -> "");
        String outcome = jobs.runHere(jobId, j -> {
            try { return CodeZaiku.runJob(store, j, ph -> { }, () -> false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        assertTrue(outcome.contains("Shelved Codebase analysis: gamma-app — security"), outcome);
        assertTrue(outcome.contains("Actual cost:") && outcome.contains("$0.42"), "actual spend must surface in job outcome: " + outcome);
        RunProgress.View view = RunProgress.of(Jobs.view(jobs.get(jobId)));
        String notice = s.told(jobId, view);
        assertTrue(notice.startsWith("Codebase analysis " + jobId + " is done"), notice);
    }

    @Test
    void costCapsSubpathExcludesBlindPreflightRefusalAndSettingsValidation() throws Exception {
        LibraryStore store = freshLib();
        Path repo = sampleRepo("monorepo");
        Files.createDirectories(repo.resolve("services/auth"));
        Files.writeString(repo.resolve("services/auth/Auth.java"), "class Auth {}\n");
        LibraryProtocol p = new LibraryProtocol(store);
        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");

        // 1. Settings validation for codezaiku_max_usd and codezaiku_optimize
        Settings.Setting maxSetting = Settings.named("codezaiku_max_usd");
        Settings.Setting optSetting = Settings.named("codezaiku_optimize");
        assertNotNull(maxSetting);
        assertNotNull(optSetting);
        assertEquals("", Settings.refuse(maxSetting, "5"));
        assertEquals("", Settings.refuse(maxSetting, "2.50"));
        assertEquals("", Settings.refuse(maxSetting, "off"));
        assertFalse(Settings.refuse(maxSetting, "-1").isEmpty());
        assertFalse(Settings.refuse(maxSetting, "0").isEmpty());
        assertFalse(Settings.refuse(maxSetting, "not-a-number").isEmpty());
        assertEquals("", Settings.refuse(optSetting, "hybrid"));
        assertEquals("", Settings.refuse(optSetting, "local-only"));
        assertFalse(Settings.refuse(optSetting, "turbo").isEmpty());

        // 2. Default $5.00 cap + codezaiku_optimize + subpath + excludes forwarded to CZ, and over-cap warning triggered
        Config.set(CodeZaiku.OPTIMIZE_SETTING, "hybrid");
        List<ObjectNode> sent = new ArrayList<>();
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> {
            sent.add(args.deepCopy());
            return new CodeZaiku.CallResult(
                    "Preflight: auth (1 repo, 2,400 code · 310,000 LOC · ~420K tokens)\n"
                    + "  Depth: standard    Optimize: hybrid    Shards: 18\n"
                    + "  Est. cost: ~$6.80-$12.40    Est. time: ~10.0 - 18.0 min    Cap: $5.00", false);
        };
        ObjectNode req = personArgs("analyze").put("path", repo.toString())
                .put("subpath", "services/auth").put("depth", "standard");
        req.putArray("excludes").add("vendor/").add("generated/");
        ObjectNode pre = p.repo(req);
        assertTrue(pre.path("needs_approval").asBoolean(), pre.toString());
        assertEquals(5.0, pre.path("max_usd").asDouble(), 0.001);
        assertEquals("hybrid", pre.path("optimize").asText());
        assertEquals("services/auth", pre.path("subpath").asText());
        assertEquals(12.4, pre.path("estimated_high_usd").asDouble(), 0.001);
        assertTrue(pre.path("exceeds_max_usd").asBoolean(), "estimate $12.40 exceeds default $5.00 cap: " + pre);
        assertTrue(pre.path("cap_notice").asText().contains("WARNING: Estimated cost (up to $12.40) exceeds your $5.00 spend cap"), pre.toString());
        assertEquals(1, sent.size());
        assertEquals(repo.resolve("services/auth").toString(), sent.get(0).path("project").asText());
        assertEquals(5.0, sent.get(0).path("maxUsd").asDouble(), 0.001);
        assertEquals("hybrid", sent.get(0).path("optimize").asText());
        assertEquals(2, sent.get(0).path("excludes").size());

        // 3. Setting codezaiku_max_usd=off marks uncapped and warns clearly regardless
        Config.set(CodeZaiku.MAX_USD_SETTING, "off");
        ObjectNode uncapped = p.repo(personArgs("analyze").put("path", repo.toString()).put("depth", "standard"));
        assertTrue(uncapped.path("uncapped").asBoolean(), uncapped.toString());
        assertTrue(uncapped.path("cap_notice").asText().contains("WARNING: No spend cap is set"), uncapped.toString());
        Config.set(CodeZaiku.MAX_USD_SETTING, "");

        // 4. Blind preflight failure in chat MUST NOT hold a yes/no confirmation prompt
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> new CodeZaiku.CallResult("Preflight timed out", true);
        List<ArrayNode> seenFail = new ArrayList<>();
        Researcher.Drive failDrive = LibrarianChatTest.scripted(List.of(
                LibrarianChatTest.tool("library_survey", "{\"op\":\"analyze\",\"path\":\"" + repo.toString().replace("\\", "\\\\") + "\",\"depth\":\"deep\"}"),
                LibrarianChatTest.say("Preflight failed, so nothing ran.")), seenFail);
        Librarian.Session failSession = Librarian.Session.open(store);
        Librarian failLib = new Librarian(store, failDrive, Librarian.person(), failSession);
        failLib.say("deeply analyze " + repo);
        assertTrue(failSession.pending().isEmpty(), "chat must NEVER ask for blind yes when preflight fails");
        boolean sawPreflightError = false;
        for (ArrayNode call : seenFail) {
            for (JsonNode m : call) {
                if ("tool".equals(m.path("role").asText()) && m.path("content").asText("").contains("Nothing was started and $0 was spent")) sawPreflightError = true;
            }
        }
        assertTrue(sawPreflightError, "chat model must receive explicit $0 preflight failure error");

        // 5. Subpath traversal, absolute path, and leading-dash excludes rejected
        assertThrows(ProtocolError.class, () -> p.repo(personArgs("analyze").put("path", repo.toString()).put("subpath", "../outside")));
        assertThrows(ProtocolError.class, () -> p.repo(personArgs("analyze").put("path", repo.toString()).put("subpath", "/etc")));
        ObjectNode badEx = personArgs("analyze").put("path", repo.toString());
        badEx.putArray("excludes").add("--evil");
        assertThrows(ProtocolError.class, () -> p.repo(badEx));

        // 6. CLI --subpath and --exclude flags
        sent.clear();
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> {
            sent.add(args.deepCopy());
            return new CodeZaiku.CallResult("Preflight: 1 file, estimated cost $0.05", false);
        };
        PrintStream oldOut = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            int rc = LibrarianCli.survey(store, new String[]{"librarian", "repo", "analyze", repo.toString(),
                    "--subpath", "services/auth", "--exclude", "vendor/", "--exclude", "testdata/", "--depth", "quick", "--preflight"});
            assertEquals(0, rc);
            assertTrue(buf.toString(StandardCharsets.UTF_8).contains("Spend cap: $5.00"), buf.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(oldOut);
        }
        assertEquals(repo.resolve("services/auth").toString(), sent.get(0).path("project").asText());
        assertEquals(2, sent.get(0).path("excludes").size());
    }

    @Test
    void cliAndSecurityBoundariesRejectHostedNonKeepersPhonesOwnFoldersAndLeadingDash() throws Exception {
        LibraryStore store = freshLib();
        Path repo = sampleRepo("delta-app");
        LibraryProtocol p = new LibraryProtocol(store);
        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");
        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> new CodeZaiku.CallResult("Parts: src (1 file)", false);

        // CLI repo map and repo impact
        PrintStream oldOut = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            int rcMap = LibrarianCli.survey(store, new String[]{"librarian", "repo", "map", repo.toString()});
            assertEquals(0, rcMap);
            assertTrue(buf.toString(StandardCharsets.UTF_8).contains("Parts: src (1 file)"), buf.toString(StandardCharsets.UTF_8));

            buf.reset();
            int rcImpact = LibrarianCli.survey(store, new String[]{"librarian", "repo", "impact", repo.toString(), "src/Main.java"});
            assertEquals(0, rcImpact);
        } finally {
            System.setOut(oldOut);
        }

        // OwnFolders refusal (~/.codezaiku)
        Path czHome = Path.of(System.getProperty("user.home")).resolve(".codezaiku");
        Files.createDirectories(czHome);
        assertThrows(ProtocolError.class, () -> p.repo(personArgs("map").put("path", czHome.toString())));

        // Leading-dash flag injection rejected
        assertThrows(ProtocolError.class, () -> p.repo(personArgs("impact").put("path", repo.toString()).put("target", "--evil")));
        assertThrows(ProtocolError.class, () -> p.repo(personArgs("analyze").put("path", repo.toString()).put("focus", "--delete")));

        // Non-keeper writer blocked
        Patrons.set(store, "did:key:zWriter", "writer", Patrons.Level.write);
        ObjectNode writerCall = M.createObjectNode().put("op", "map").put("path", repo.toString());
        writerCall.putObject("patron").put("did", "did:key:zWriter").put("name", "writer").put("runtime", "mcp");
        assertThrows(ProtocolError.class, () -> p.repo(writerCall));

        // Paired phone blocked
        Patrons.Patron phone = new Patrons.Patron("person", "my-phone", PhoneRules.RUNTIME + "ph1");
        for (String op : List.of("analyze", "map", "impact", "spec", "products", "ui_audit")) {
            assertNotNull(PhoneRules.refusal(store, phone, "library_survey", M.createObjectNode().put("op", op)), "phone must refuse " + op);
        }

        // Hosted multi-account mode blocked
        Hosted.begin(store);
        try {
            assertThrows(ProtocolError.class, () -> p.repo(personArgs("map").put("path", repo.toString())));
            assertThrows(ProtocolError.class, () -> p.repo(personArgs("analyze").put("path", repo.toString())));
            assertThrows(ProtocolError.class, () -> p.repo(personArgs("products").put("action", "list")));
            assertThrows(ProtocolError.class, () -> p.survey(personArgs("ui_audit").put("url", "http://127.0.0.1:4321")));
            assertThrows(ProtocolError.class, () -> p.mcp(personArgs("add").put("name", "codezaiku")));
        } finally {
            Hosted.end(store);
        }
    }

    @Test
    void htmlExplorerSpecHandoffProductsTopologyAndUiAuditEndToEnd() throws Exception {
        LibraryStore store = freshLib();
        Path repo = sampleRepo("atlas-service");
        LibraryProtocol p = new LibraryProtocol(store);
        CodeZaiku.LAUNCHER = () -> List.of("/usr/local/bin/codezaiku");
        byte[] tinyPng = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

        CodeZaiku.INVOKER = (st, tool, args, timeout, stop) -> {
            if (tool.equals("analyze")) {
                Files.writeString(Path.of(args.path("out").asText()), "# Atlas Architecture\n\nModules: api, core.\n");
                return new CodeZaiku.CallResult("Wrote BRIEFING.md", false);
            }
            if (tool.equals("analyze_spec")) {
                Path outDir = Path.of(args.path("out").asText());
                Files.createDirectories(outDir.resolve("milestones"));
                Files.writeString(outDir.resolve("REBUILD_SPEC.md"), "# Atlas Rebuild Spec\n\nEndpoints: GET /status\n");
                Files.writeString(outDir.resolve("rebuild-spec.json"), "{\"milestones\":[\"M01\"]}\n");
                Files.writeString(outDir.resolve("milestones/M01-core.md"), "# Milestone 1\n\nImplement /status.\n");
                return new CodeZaiku.CallResult("Wrote spec", false);
            }
            if (tool.equals("analyze_products")) {
                String action = args.path("action").asText("list");
                if ("list".equals(action)) return new CodeZaiku.CallResult("Detected 1 product: acme (api, web)", false);
                if ("stitch".equals(action)) {
                    String fmt = args.path("format").asText("md");
                    Path out = Path.of(args.path("out").asText());
                    if ("html".equals(fmt)) Files.writeString(out, "<!doctype html><html><body><h1>Acme Topology</h1></body></html>");
                    else Files.writeString(out, "# Acme Cross-Repo Topology\n\n- api -> web via REST\n");
                    return new CodeZaiku.CallResult("Stitched acme at $0", false);
                }
            }
            return new CodeZaiku.CallResult("ok", false);
        };

        CodeZaiku.CLI_RUNNER = (st, subArgs, timeout, stop) -> {
            if (subArgs.size() >= 2 && "analyze".equals(subArgs.get(0)) && "export".equals(subArgs.get(1))) {
                int outIdx = subArgs.indexOf("--out");
                if (outIdx > 0 && outIdx + 1 < subArgs.size()) {
                    Files.writeString(Path.of(subArgs.get(outIdx + 1)), "<!doctype html><html><body><h1>Atlas Explorer</h1><svg></svg></body></html>");
                }
                return new CodeZaiku.CliResult(0, "Wrote html export", "");
            }
            if (!subArgs.isEmpty() && "ui-audit".equals(subArgs.get(0))) {
                int outIdx = subArgs.indexOf("--out");
                Path outDir = Path.of(subArgs.get(outIdx + 1));
                Files.createDirectories(outDir);
                Path shot = outDir.resolve("desktop-light.png");
                Files.write(shot, tinyPng);
                // Exit code 1 simulates a P0 finding — RZ must still parse the valid JSON report!
                String json = "{\"url\":\"" + subArgs.get(1).replace("\\", "\\\\") + "\","
                        + "\"scorecard\":{\"total\":15,\"max\":20,\"band\":\"Good\",\"layout\":4,\"theme\":3,\"contrast\":3,\"responsive\":2,\"craft\":3,\"p0\":1,\"p1\":0,\"p2\":1,\"p3\":0},"
                        + "\"viewports\":[{\"label\":\"desktop\",\"theme\":\"light\",\"width\":1280,\"height\":800,\"horizontalOverflowPx\":12,\"consoleErrors\":[],\"pageErrors\":[],\"screenshot\":\"" + shot.toString().replace("\\", "\\\\") + "\"}],"
                        + "\"findings\":[{\"severity\":\"P0\",\"ruleId\":\"horizontal-overflow\",\"viewport\":\"desktop\",\"theme\":\"light\",\"message\":\"Horizontal overflow detected\",\"evidence\":\"12px\"}]}";
                return new CodeZaiku.CliResult(1, json, "");
            }
            return new CodeZaiku.CliResult(1, "", "unexpected");
        };

        // A. Analyze exports standalone HTML Explorer + serves it sandboxed inline under /exports/
        ObjectNode analyzed = p.repo(personArgs("analyze").put("path", repo.toString()));
        assertFalse(analyzed.path("html_export").asText().isEmpty(), analyzed.toString());
        assertTrue(analyzed.path("html_url").asText().startsWith("/exports/codezaiku-"), analyzed.toString());

        // B. Spec produces downloadable ZIP bundle + build_command, and direct out_dir when requested
        ObjectNode specBundled = p.repo(personArgs("spec").put("path", repo.toString()).put("depth", "static"));
        assertEquals(1, specBundled.path("milestones_count").asInt());
        assertTrue(specBundled.path("spec_bundle_url").asText().endsWith(".zip"), specBundled.toString());
        assertTrue(specBundled.path("build_command").asText().contains("codezaiku analyze build"), specBundled.toString());

        Path directOut = tmp.resolve("ready-spec");
        ObjectNode specDirect = p.repo(personArgs("spec").put("path", repo.toString()).put("depth", "static").put("out_dir", directOut.toString()));
        assertEquals(directOut.toString(), specDirect.path("spec_out_dir").asText());
        assertTrue(Files.isRegularFile(directOut.resolve("REBUILD_SPEC.md")));
        assertTrue(Files.isRegularFile(directOut.resolve("milestones/M01-core.md")));
        assertTrue(specDirect.path("build_command").asText().contains(directOut.toString()), specDirect.toString());
        // Refuse out_dir inside library root
        assertThrows(ProtocolError.class, () -> p.repo(personArgs("spec").put("path", repo.toString()).put("depth", "static").put("out_dir", store.root().resolve("bad").toString())));

        // C. Cross-repo products list (read-only immediate in chat) and stitch (shelved + HTML Explorer)
        assertFalse(Librarian.waitsForYes("library_survey", M.createObjectNode().put("op", "products").put("action", "list")));
        assertTrue(Librarian.waitsForYes("library_survey", M.createObjectNode().put("op", "products").put("action", "stitch")));
        ObjectNode prodList = p.repo(personArgs("products").put("action", "list"));
        assertTrue(prodList.path("text").asText().contains("acme"), prodList.toString());

        ObjectNode stitchReq = personArgs("products").put("action", "stitch").put("product_name", "acme");
        stitchReq.putArray("repos").add("api").add("web");
        ObjectNode stitched = p.repo(stitchReq);
        assertTrue(stitched.path("locator").asText().startsWith("codezaiku://products/acme-"), stitched.toString());
        assertTrue(stitched.path("html_url").asText().startsWith("/exports/codezaiku-product-acme-"), stitched.toString());
        assertNotNull(store.finding(stitched.path("claim_id").asText()));

        // D. Headless Chromium UI audit: parses exit-1 P0 report, stores screenshots in /images/, enforces SSRF rules
        Path localHtml = tmp.resolve("sample-page.html");
        Files.writeString(localHtml, "<!doctype html><html><body><h1>Demo</h1></body></html>");
        ObjectNode audit = p.survey(personArgs("ui_audit").put("path", localHtml.toString()));
        assertEquals(15, audit.path("scorecard").path("total").asInt(), audit.toString());
        assertEquals(1, audit.path("screenshots").size(), audit.toString());
        assertTrue(audit.path("screenshots").get(0).path("url").asText().startsWith("/images/"), audit.toString());
        assertTrue(audit.path("text").asText().contains("Horizontal overflow detected"), audit.toString());
        assertNotNull(store.finding(audit.path("claim_id").asText()));

        // SSRF checks on ui_audit URLs: link-local metadata & non-http refused; keeper loopback allowed unless FETCH_PRIVATE=deny
        assertThrows(ProtocolError.class, () -> p.survey(personArgs("ui_audit").put("url", "http://169.254.169.254/latest/meta-data")));
        assertThrows(ProtocolError.class, () -> p.survey(personArgs("ui_audit").put("url", "file:///etc/passwd")));
        ObjectNode localAudit = p.survey(personArgs("ui_audit").put("url", "http://127.0.0.1:4321"));
        assertEquals(15, localAudit.path("scorecard").path("total").asInt());
        Config.set("RESEARCHZOSHO_FETCH_PRIVATE", "deny");
        assertThrows(ProtocolError.class, () -> p.survey(personArgs("ui_audit").put("url", "http://127.0.0.1:4321")));
        Config.set("RESEARCHZOSHO_FETCH_PRIVATE", "");

        // Verify HTTP serving of sandboxed HTML Explorer, ZIP spec bundle, and kept audit screenshot
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + d.port();
        try {
            HttpResponse<String> htmlResp = http.send(HttpRequest.newBuilder(URI.create(base + analyzed.path("html_url").asText())).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, htmlResp.statusCode());
            assertTrue(htmlResp.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
            String csp = htmlResp.headers().firstValue("Content-Security-Policy").orElse("");
            assertTrue(csp.contains("sandbox") && csp.contains("default-src 'none'"), "HTML export must be strictly sandboxed: " + csp);
            assertTrue(htmlResp.headers().firstValue("Content-Disposition").isEmpty(), "HTML Explorer opens inline, not as forced attachment");
            assertTrue(htmlResp.body().contains("Atlas Explorer"));

            HttpResponse<byte[]> zipResp = http.send(HttpRequest.newBuilder(URI.create(base + specBundled.path("spec_bundle_url").asText())).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, zipResp.statusCode());
            assertEquals("application/zip", zipResp.headers().firstValue("Content-Type").orElse(""));
            List<String> zipNames = new ArrayList<>();
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipResp.body()))) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) zipNames.add(e.getName());
            }
            assertTrue(zipNames.contains("REBUILD_SPEC.md") && zipNames.contains("milestones/M01-core.md"), zipNames.toString());

            HttpResponse<byte[]> imgResp = http.send(HttpRequest.newBuilder(URI.create(base + audit.path("screenshots").get(0).path("url").asText())).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, imgResp.statusCode());
            assertTrue(imgResp.body().length > 0);
        } finally {
            d.stop();
        }
    }
}
