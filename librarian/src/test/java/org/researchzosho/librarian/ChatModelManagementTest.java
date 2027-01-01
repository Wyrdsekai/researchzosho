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
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.aws.Bedrock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Single-user model lookup, server switching, hosted/Bedrock setup, local model installation jobs, secret-safe key handling,
 * /model slash subcommands, and security boundaries (multi-account hosted, read-only reader, non-keeper, paired phone).
 */
class ChatModelManagementTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir Path tmp;
    private String oldHome;
    private Setup.Probe oldProbe;
    private Function<String, List<String[]>> oldLocalScan;
    private Function<String, String> oldHfFetch;
    private Function<String, List<Anthropic.Model>> oldAnthropic;
    private Function<String, List<String>> oldOpenAi;
    private Function<String, List<Bedrock.Model>> oldBedrock;
    private Function<String, String> oldPriceFetch;
    private ModelInstall.Runner oldInstallRunner;
    private ModelServer.Os oldOs;
    private ModelServer.Runner oldMsRunner;
    private ModelServer.Downloader oldMsDownloader;
    private Predicate<String> oldMsHealth;

    @BeforeEach
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        oldProbe = ModelLookup.PROBE;
        oldLocalScan = ModelLookup.LOCAL_SCAN;
        oldHfFetch = ModelLookup.HF_FETCH;
        oldAnthropic = ModelLookup.ANTHROPIC_MODELS;
        oldOpenAi = ModelLookup.OPENAI_MODELS;
        oldBedrock = ModelLookup.BEDROCK_MODELS;
        oldPriceFetch = PriceList.FETCH;
        oldInstallRunner = ModelInstall.RUNNER;
        oldOs = ModelServer.os;
        oldMsRunner = ModelServer.runner;
        oldMsDownloader = ModelServer.downloader;
        oldMsHealth = ModelServer.health;
    }

    @AfterEach
    void tearDown() {
        ModelLookup.PROBE = oldProbe;
        ModelLookup.LOCAL_SCAN = oldLocalScan;
        ModelLookup.HF_FETCH = oldHfFetch;
        ModelLookup.ANTHROPIC_MODELS = oldAnthropic;
        ModelLookup.OPENAI_MODELS = oldOpenAi;
        ModelLookup.BEDROCK_MODELS = oldBedrock;
        PriceList.FETCH = oldPriceFetch;
        ModelInstall.RUNNER = oldInstallRunner;
        ModelServer.os = oldOs;
        ModelServer.runner = oldMsRunner;
        ModelServer.downloader = oldMsDownloader;
        ModelServer.health = oldMsHealth;
        System.setProperty("user.home", oldHome);
        Config.invalidate();
    }

    private LibraryStore freshLib() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        return store;
    }

    private static ObjectNode personArgs(String op) {
        ObjectNode a = M.createObjectNode().put("op", op);
        a.putObject("patron").put("did", "person").put("name", "").put("runtime", "cli");
        return a;
    }

    private static Setup.Probe probeOf(Map<String, List<String>> modelsByBase, Map<String, String> chatByKey) {
        return new Setup.Probe() {
            @Override public List<String> models(String base, String key) { return modelsByBase.get(Config.driveBase(base)); }
            @Override public String chat(String base, String model, String key) {
                return chatByKey.getOrDefault(Config.driveBase(base) + "|" + model, "ready");
            }
            @Override public boolean embeds(String base, String key) { return false; }
            @Override public ModelSlots.Plan slots(String base, String model) { return null; }
        };
    }

    /** Fake Linux machine with a 24 GB NVIDIA GPU and 64 GB RAM so ModelServer.suggested/plan work hermetically. */
    private void fake24GbLinuxBox() {
        ModelServer.os = ModelServer.Os.linux;
        ModelServer.health = u -> false;
        ModelServer.runner = cmd -> {
            String joined = String.join(" ", cmd);
            if (joined.contains("MemTotal")) return new ModelServer.Result(0, (64L * 1073741824L) + "\n");
            if (joined.contains("nvidia-smi") && joined.contains("memory.free")) return new ModelServer.Result(0, "24576\n");
            if (joined.contains("nvidia-smi") && joined.contains("uuid")) return new ModelServer.Result(0, "0, NVIDIA RTX 4090, 24576, GPU-0000\n");
            if (joined.contains("nvidia-smi")) return new ModelServer.Result(0, "NVIDIA RTX 4090, 24576\n");
            if (joined.contains("docker info")) return new ModelServer.Result(0, "Runtimes: nvidia runc\n");
            if (joined.contains("docker --version")) return new ModelServer.Result(0, "Docker version 27.0.0\n");
            return new ModelServer.Result(0, "");
        };
    }

    @Test
    void modelsTurnLetsActionRequestsThroughToTheChatModelWhileKeepingStatusAndDefaultSwitches() throws Exception {
        Config.set("RESEARCHZOSHO_DRIVE", "http://homebox:8212");
        Config.set("RESEARCHZOSHO_MODEL", "qwen3.8-27b");
        ModelEntries.put("deepseek", "openrouter", "deepseek/deepseek-v4.1-flash", "0.05/0.50", null, null, null);
        Config.set(DriveClient.hostKeySetting("openrouter.ai"), "sk-or-test-key");

        // Status & saved-entry switches still stay with ModelsTurn
        for (String kept : List.of("which model is the default?", "which models do we have?", "is deepseek set up?", "make deepseek the default")) {
            assertTrue(ModelsTurn.about(kept), "expected ModelsTurn to handle: " + kept);
        }

        // Action requests must pass through to the chat LLM (so it can call library_models / library_settings)
        for (String action : List.of(
                "add a hosted model on openrouter",
                "what hosted models are available on openrouter?",
                "look up deepseek models on openrouter",
                "change the model server to http://192.168.1.20:8080",
                "point the default model to http://192.168.1.20:8080",
                "download and install a new local model",
                "what local models fit my GPU?",
                "remove the deepseek model",
                "test the deepseek model",
                "stop the local model server",
                "uninstall the local model",
                "prune unused local models",
                "switch the default model to bedrock:us-east-1")) {
            assertFalse(ModelsTurn.about(action), "ModelsTurn must not hijack action request: " + action);
        }
    }

    @Test
    void lookupCoversLocalMeasuredRowsRunningServersHuggingFaceOpenRouterAnthropicOpenAiBedrockAndCustomServer() throws Exception {
        LibraryStore store = freshLib();
        LibraryProtocol p = new LibraryProtocol(store);
        fake24GbLinuxBox();

        // 1. Local lookup: measured rows + answering local servers
        ModelLookup.LOCAL_SCAN = d -> List.<String[]>of(new String[]{"http://127.0.0.1:11434", "qwen3:8b, llama3.3:70b", "qwen3:8b"});
        ModelLookup.HF_FETCH = url -> {
            if (url.contains("/api/models/unsloth/Mistral-Small-GGUF")) {
                return "{\"sha\":\"0123456789abcdef0123456789abcdef01234567\",\"siblings\":["
                        + "{\"rfilename\":\"Mistral-Small-Q4_K_M.gguf\",\"size\":14000000000,\"lfs\":{\"oid\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"size\":14000000000}},"
                        + "{\"rfilename\":\"mmproj-F16.gguf\",\"size\":900000000}]}";
            }
            if (url.contains("filter=gguf")) {
                return "[{\"id\":\"unsloth/Mistral-Small-GGUF\",\"downloads\":50000,\"likes\":300}]";
            }
            return null;
        };
        ObjectNode local = p.models(personArgs("lookup"));
        assertEquals("local", local.path("mode").asText());
        assertEquals(ModelServer.ROWS.size(), local.path("installable").size());
        assertTrue(local.path("installable").toString().contains("\"fits\":true"), local.toString());
        assertEquals(1, local.path("servers").size());
        assertEquals("http://127.0.0.1:11434", local.path("servers").get(0).path("drive").asText());

        // 2. Hugging Face GGUF search + repo file lookup
        ObjectNode hfSearch = p.models(personArgs("lookup").put("drive", "gguf").put("query", "mistral"));
        assertEquals("gguf", hfSearch.path("mode").asText());
        assertEquals("unsloth/Mistral-Small-GGUF", hfSearch.path("repos").get(0).path("repo").asText());

        ObjectNode hfFiles = p.models(personArgs("lookup").put("drive", "unsloth/Mistral-Small-GGUF"));
        assertEquals("0123456789abcdef0123456789abcdef01234567", hfFiles.path("revision").asText());
        assertEquals(1, hfFiles.path("files").size(), "mmproj filtered out: " + hfFiles);
        assertEquals("Mistral-Small-Q4_K_M.gguf", hfFiles.path("files").get(0).path("file").asText());
        assertFalse(hfFiles.path("files").get(0).path("measured").asBoolean(true));

        // 3. OpenRouter public catalog (works even without key!)
        PriceList.FETCH = url -> "{\"data\":["
                + "{\"id\":\"deepseek/deepseek-v4.1-flash\",\"name\":\"DeepSeek V4.1 Flash\",\"context_length\":131072,\"pricing\":{\"prompt\":\"0.00000005\",\"completion\":\"0.00000050\",\"input_cache_read\":\"0.00000001\"},\"architecture\":{\"input_modalities\":[\"text\"]}},"
                + "{\"id\":\"google/gemini-4-argon\",\"name\":\"Gemini 4 Argon\",\"context_length\":1000000,\"pricing\":{\"prompt\":\"0.00000030\",\"completion\":\"0.00000120\"},\"architecture\":{\"input_modalities\":[\"text\",\"image\"]}}]}";
        ObjectNode or = p.models(personArgs("lookup").put("drive", "openrouter").put("query", "gemini"));
        assertEquals("missing", or.path("key").asText());
        assertEquals(1, or.path("total").asInt());
        assertEquals("google/gemini-4-argon", or.path("models").get(0).path("id").asText());
        assertTrue(or.path("models").get(0).path("sees").asBoolean());
        assertEquals("0.3/1.2", or.path("models").get(0).path("prices").asText());

        // 4. Anthropic missing key vs keyed
        ObjectNode anthMissing = p.models(personArgs("lookup").put("drive", "anthropic"));
        assertEquals("missing", anthMissing.path("key").asText());
        assertEquals(0, anthMissing.path("total").asInt());
        Config.set(DriveClient.hostKeySetting("api.anthropic.com"), "sk-ant-test-key");
        ModelLookup.ANTHROPIC_MODELS = k -> List.of(new Anthropic.Model("claude-fable-5-1", "Claude Fable 5.1", 200_000, 64_000));
        ObjectNode anth = p.models(personArgs("lookup").put("drive", "anthropic").put("query", "fable"));
        assertEquals("kept", anth.path("key").asText());
        assertEquals("claude-fable-5-1", anth.path("models").get(0).path("id").asText());

        // 5. OpenAI keyed
        Config.set(DriveClient.hostKeySetting("api.openai.com"), "sk-openai-test-key");
        ModelLookup.OPENAI_MODELS = k -> List.of("gpt-6.1-sol", "gpt-6.1-mini");
        ObjectNode oai = p.models(personArgs("lookup").put("drive", "openai").put("query", "sol"));
        assertEquals(1, oai.path("total").asInt());
        assertEquals("gpt-6.1-sol", oai.path("models").get(0).path("id").asText());

        // 6. Amazon Bedrock
        ModelLookup.BEDROCK_MODELS = d -> List.of(new Bedrock.Model("us.anthropic.claude-fable-5-1-v1:0", "Claude Fable 5.1", "Anthropic", true, false, false, true));
        ObjectNode br = p.models(personArgs("lookup").put("drive", "bedrock:us-east-1").put("query", "fable"));
        assertEquals(1, br.path("total").asInt());
        assertTrue(br.path("models").get(0).path("sees").asBoolean());

        // 7. Arbitrary OpenAI-compatible server URL
        ModelLookup.PROBE = probeOf(Map.of("http://127.0.0.1:11434", List.of("qwen3:8b", "gemma4:12b")), Map.of());
        ObjectNode srv = p.models(personArgs("lookup").put("drive", "http://127.0.0.1:11434").put("query", "gemma"));
        assertEquals("not needed", srv.path("key").asText());
        assertEquals(1, srv.path("total").asInt());
        assertEquals("gemma4:12b", srv.path("models").get(0).path("id").asText());
    }

    @Test
    void useOpSwitchesToSavedEntryNewServerMultiModelSelectionOrBedrock() throws Exception {
        LibraryStore store = freshLib();
        LibraryProtocol p = new LibraryProtocol(store);
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        Config.set("RESEARCHZOSHO_MODEL", "old-model");

        // Multi-model server with no model specified asks which one without changing default
        ModelLookup.PROBE = probeOf(
                Map.of("http://127.0.0.1:11434", List.of("qwen3:8b", "gemma4:12b"),
                       "http://127.0.0.1:8090", List.of("solo-model")),
                Map.of("http://127.0.0.1:11434|gemma4:12b", "ready",
                       "http://127.0.0.1:8090|solo-model", "ready",
                       "http://127.0.0.1:11434|qwen3:8b", "!out of memory"));

        ObjectNode multi = p.models(personArgs("use").put("drive", "http://127.0.0.1:11434"));
        assertFalse(multi.path("changed").asBoolean());
        assertEquals(2, multi.path("models").size());
        assertEquals("http://127.0.0.1:8080", Config.get("RESEARCHZOSHO_DRIVE"));

        // Single-model server auto-selects and switches
        ObjectNode solo = p.models(personArgs("use").put("drive", "http://127.0.0.1:8090"));
        assertTrue(solo.path("changed").asBoolean());
        assertEquals("http://127.0.0.1:8090", Config.get("RESEARCHZOSHO_DRIVE"));
        assertEquals("solo-model", Config.get("RESEARCHZOSHO_MODEL"));

        // Hello failure refuses without changing default
        assertThrows(ProtocolError.class, () -> p.models(personArgs("use").put("drive", "http://127.0.0.1:11434").put("model", "qwen3:8b")));
        assertEquals("http://127.0.0.1:8090", Config.get("RESEARCHZOSHO_DRIVE"));

        // Explicit working model + entry name saves entry AND makes it default
        ObjectNode named = p.models(personArgs("use").put("name", "ollama-gemma").put("drive", "http://127.0.0.1:11434").put("model", "gemma4:12b"));
        assertTrue(named.path("changed").asBoolean());
        assertEquals("http://127.0.0.1:11434", Config.get("RESEARCHZOSHO_DRIVE"));
        assertEquals("gemma4:12b", Config.get("RESEARCHZOSHO_MODEL"));
        assertNotNull(ModelEntries.get("ollama-gemma"));

        // Bedrock named entry + use
        ObjectNode br = p.models(personArgs("use").put("name", "br-fable").put("drive", "bedrock:us-east-1").put("model", "us.anthropic.claude-fable-5-1-v1:0"));
        assertTrue(br.path("changed").asBoolean());
        assertEquals("bedrock:us-east-1", Config.get("RESEARCHZOSHO_DRIVE"));
        assertEquals("us.anthropic.claude-fable-5-1-v1:0", Config.get("RESEARCHZOSHO_MODEL"));
        ModelEntries.Entry brEntry = ModelEntries.get("br-fable");
        assertNotNull(brEntry);
        assertTrue(brEntry.hosted());
        assertTrue(ModelEntries.keyKept(brEntry));
        assertEquals("not needed", ModelEntries.keyWord(brEntry));

        // Switch back to saved entry by name
        ObjectNode back = p.models(personArgs("use").put("name", "ollama-gemma"));
        assertTrue(back.path("changed").asBoolean());
        assertEquals("gemma4:12b", Config.get("RESEARCHZOSHO_MODEL"));
    }

    @Test
    void localInstallRunsAsBackgroundJobVerifiesSha256AndWorksThroughChatConfirmation() throws Exception {
        LibraryStore store = freshLib();
        fake24GbLinuxBox();

        // 1. fetchPinned verifies exact byte size and SHA-256
        byte[] payload = "fake-gguf-bytes-for-pin-check".getBytes(StandardCharsets.UTF_8);
        String goodSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        ModelServer.downloader = (url, dest) -> Files.write(dest, payload);
        Path goodDest = tmp.resolve("models-test").resolve("good.gguf");
        Files.createDirectories(goodDest.getParent());
        ModelServer.fetchPinned("https://huggingface.co/test/repo/resolve/0123456789abcdef0123456789abcdef01234567/good.gguf",
                goodDest, payload.length, goodSha, null);
        assertTrue(Files.isRegularFile(goodDest));

        Path badDest = tmp.resolve("models-test").resolve("bad.gguf");
        assertThrows(Exception.class, () -> ModelServer.fetchPinned(
                "https://huggingface.co/test/repo/resolve/0123456789abcdef0123456789abcdef01234567/bad.gguf",
                badDest, payload.length, "0".repeat(64), null));
        assertFalse(Files.exists(badDest));
        assertFalse(Files.exists(badDest.resolveSibling("bad.gguf.part")));

        // 2. GoAhead NEVER auto-runs install/stop/uninstall/prune
        for (String op : List.of("install", "stop", "uninstall", "prune")) {
            assertEquals(GoAhead.Kind.NEVER, GoAhead.kind("library_models", M.createObjectNode().put("op", op)), op);
        }

        // 3. Chat flow: LLM calls lookup (immediate) -> install (held for yes) -> user says yes -> job filed & watched
        List<String> installedModels = new ArrayList<>();
        ModelInstall.RUNNER = (st, job, prog, stop) -> {
            prog.accept("Downloading...");
            installedModels.add(job.path("args").path("model").asText());
            return "The library now uses " + job.path("args").path("model").asText() + " at " + ModelServer.URL + ".";
        };
        List<ArrayNode> seen = new ArrayList<>();
        Researcher.Drive drive = LibrarianChatTest.scripted(List.of(
                LibrarianChatTest.tool("library_models", "{\"op\":\"lookup\",\"drive\":\"local\"}"),
                LibrarianChatTest.tool("library_models", "{\"op\":\"install\",\"model\":\"gemma-4-e4b\"}"),
                LibrarianChatTest.say("Gemma 4 E4B fits your GPU. Confirm below to install it.")), seen);
        Librarian.Session s = Librarian.Session.open(store);
        Librarian lib = new Librarian(store, drive, Librarian.person(), s);
        String first = lib.say("download and install a small local model");
        assertTrue(first.contains("gemma-4-e4b") || first.contains("Gemma"), first);
        assertFalse(s.pending().isEmpty(), "install must wait for explicit yes");
        boolean sawFencedLookup = false;
        for (ArrayNode call : seen) {
            for (JsonNode m : call) {
                if ("tool".equals(m.path("role").asText()) && m.path("content").asText("").contains("<<<MODEL LIST ")) sawFencedLookup = true;
            }
        }
        assertTrue(sawFencedLookup, "lookup results passed to the chat model must be fenced as untrusted data");

        String confirmed = lib.say("yes");
        assertTrue(confirmed.contains("Started J-"), confirmed);
        assertEquals(1, s.watched().size(), "chat must watch the model-install job");
        String jobId = s.watched().get(0);

        // Execute the queued job in-process (simulating daemon worker even when no model answers)
        Jobs jobs = new Jobs(store, j -> "");
        String outcome = jobs.runHere(jobId, j -> {
            try { return ModelInstall.runJob(store, j, p -> { }, () -> false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        assertEquals(List.of("gemma-4-e4b"), installedModels);
        assertTrue(outcome.contains("gemma-4-e4b"), outcome);

        // Session.told announces model-install completion clearly
        RunProgress.View view = RunProgress.of(Jobs.view(jobs.get(jobId)));
        String notice = s.told(jobId, view);
        assertTrue(notice.startsWith("Model install " + jobId + " is done"), notice);
    }

    @Test
    void apiKeysInDirectChatAndSlashCommandNeverReachLlmAndAreRedactedInSessionLog() throws Exception {
        LibraryStore store = freshLib();
        AtomicInteger calls = new AtomicInteger();
        Researcher.Drive neverCalled = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
                calls.incrementAndGet();
                throw new AssertionError("LLM must not see raw key");
            }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                calls.incrementAndGet();
                throw new AssertionError("LLM must not see raw key");
            }
            @Override public int contextWindow() { return 16384; }
        };
        Librarian.Session s = Librarian.Session.open(store);
        Librarian lib = new Librarian(store, neverCalled, Librarian.person(), s);

        String testKey = "made-up-openrouter-key-for-test-9876";
        String reply = lib.say("set my openrouter api key to " + testKey);
        assertEquals(0, calls.get(), "raw key must never be sent to chat LLM");
        assertEquals(testKey, DriveClient.hostKey("openrouter.ai"));
        assertTrue(reply.contains("…876") && !reply.contains(testKey), reply);
        for (ObjectNode msg : s.messages()) {
            assertFalse(msg.path("content").asText("").contains(testKey), "raw key must never be stored in chat history: " + msg);
        }

        // Slash command redaction & execution
        String slashKey = "made-up-anthropic-key-for-test-4321";
        String slashLine = "/model key anthropic " + slashKey;
        String redacted = ChatCommands.redact(slashLine);
        assertFalse(redacted.contains(slashKey));
        assertTrue(redacted.endsWith("…321"), redacted);

        ChatCommands.Front front = new ChatCommands.Front() {
            @Override public Librarian.Session session() { return s; }
            @Override public String open() throws IOException { return s.id; }
            @Override public Librarian.Session resume(String id) { return s; }
        };
        String slashReply = ChatCommands.reply(store, Patrons.Patron.PERSON, "terminal", slashLine, false, front);
        assertNotNull(slashReply);
        assertEquals(slashKey, DriveClient.hostKey("api.anthropic.com"));
        assertFalse(slashReply.contains(slashKey));
    }

    @Test
    void multiAccountHostedReadersNonKeepersPhoneAndDisabledLocalHelpersAreBlocked() throws Exception {
        LibraryStore store = freshLib();
        LibraryProtocol p = new LibraryProtocol(store);
        fake24GbLinuxBox();

        // 1. Non-keeper writer cannot install/stop/uninstall/prune
        Patrons.set(store, "did:key:zWriter", "writer", Patrons.Level.write);
        ObjectNode writerInstall = M.createObjectNode().put("op", "install").put("model", "gemma-4-e4b");
        writerInstall.putObject("patron").put("did", "did:key:zWriter").put("name", "writer").put("runtime", "mcp");
        assertThrows(ProtocolError.class, () -> p.models(writerInstall));

        // 2. Read-only reader cannot use or lookup
        Patrons.set(store, "did:key:zReader", "reader", Patrons.Level.read);
        ObjectNode readerUse = M.createObjectNode().put("op", "use").put("name", "default");
        readerUse.putObject("patron").put("did", "did:key:zReader").put("name", "reader").put("runtime", "mcp");
        assertThrows(ProtocolError.class, () -> p.models(readerUse));

        // 3. Paired phone cannot call lookup/use/install/stop/uninstall/prune
        Patrons.Patron phone = new Patrons.Patron("person", "my-phone", PhoneRules.RUNTIME + "ph1");
        for (String op : List.of("lookup", "use", "install", "stop", "uninstall", "prune", "add", "key")) {
            assertNotNull(PhoneRules.refusal(store, phone, "library_models", M.createObjectNode().put("op", op)), "phone must refuse " + op);
        }
        assertNull(PhoneRules.refusal(store, phone, "library_models", M.createObjectNode().put("op", "list")));

        // 4. Local helpers off refuses install
        Config.set(Helpers.LOCAL, "off");
        assertThrows(ProtocolError.class, () -> p.models(personArgs("install").put("model", "gemma-4-e4b")));
        Config.set(Helpers.LOCAL, "on");

        // 5. Multi-account hosted mode refuses ALL library_models ops and /model subcommands
        Hosted.begin(store);
        try {
            assertThrows(ProtocolError.class, () -> p.models(personArgs("lookup")));
            assertThrows(ProtocolError.class, () -> p.models(personArgs("use").put("name", "default")));
            assertThrows(ProtocolError.class, () -> p.models(personArgs("install").put("model", "gemma-4-e4b")));
            Librarian.Session s = Librarian.Session.open(store);
            ChatCommands.Front front = new ChatCommands.Front() {
                @Override public Librarian.Session session() { return s; }
                @Override public String open() { return s.id; }
                @Override public Librarian.Session resume(String id) { return s; }
            };
            String blocked = ChatCommands.reply(store, Patrons.Patron.PERSON, "web:" + s.id, "/model lookup", false, front);
            assertEquals(Hosted.MACHINE, blocked);
        } finally {
            Hosted.end(store);
        }
    }

    @Test
    void webSettingsAndCliExposeLookupSwitchRemoveAndInstallParity() throws Exception {
        LibraryStore store = freshLib();
        fake24GbLinuxBox();
        ModelLookup.PROBE = probeOf(Map.of("http://192.168.1.55:8080", List.of("qwen3.8-27b")), Map.of());
        PriceList.FETCH = u -> """
                {"data":[{"id":"deepseek/deepseek-v4.1-flash","name":"DeepSeek V4.1 Flash","context_length":131072,
                "pricing":{"prompt":"0.00000005","completion":"0.00000050"},"architecture":{"modality":"text->text"}}]}
                """;
        ModelEntries.put("workstation", "http://192.168.1.55:8080", "qwen3.8-27b", null, null, null, null);
        ModelEntries.put("aws", "bedrock:us-east-1", "anthropic.claude-sonnet-4-6-v1", null, null, null, null);

        // Web /settings renders Bedrock key status, lookup form, install form, and handles model_lookup / model_use / model_remove
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + d.port();
        try {
            HttpResponse<String> get = http.send(HttpRequest.newBuilder(URI.create(base + "/settings")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, get.statusCode());
            assertTrue(get.body().contains("uses your AWS sign-in"), get.body());
            assertTrue(get.body().contains("name=\"op\" value=\"model_lookup\""), get.body());
            assertTrue(get.body().contains("name=\"op\" value=\"model_install\""), get.body());

            HttpResponse<String> lookup = http.send(HttpRequest.newBuilder(URI.create(base + "/settings"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=model_lookup&drive=openrouter&query=deepseek")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, lookup.statusCode());
            assertTrue(lookup.body().contains("deepseek/deepseek-v4.1-flash"), lookup.body());

            HttpResponse<String> use = http.send(HttpRequest.newBuilder(URI.create(base + "/settings"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=model_use&name=workstation")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, use.statusCode());
            assertEquals("http://192.168.1.55:8080", Config.get("RESEARCHZOSHO_DRIVE"));
            assertEquals("qwen3.8-27b", Config.get("RESEARCHZOSHO_MODEL"));

            HttpResponse<String> rm = http.send(HttpRequest.newBuilder(URI.create(base + "/settings"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=model_remove&name=aws")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rm.statusCode());
            assertNull(ModelEntries.get("aws"));
        } finally {
            d.stop();
        }

        // CLI models lookup and models use
        PrintStream oldOut = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            int rcLookup = LibrarianCli.modelsCommand(store, new String[]{"librarian", "models", "lookup", "openrouter", "deepseek"});
            assertEquals(0, rcLookup);
            assertTrue(buf.toString(StandardCharsets.UTF_8).contains("deepseek/deepseek-v4.1-flash"), buf.toString(StandardCharsets.UTF_8));

            buf.reset();
            int rcUse = LibrarianCli.modelsCommand(store, new String[]{"librarian", "models", "use", "http://192.168.1.55:8080", "--save", "lab"});
            assertEquals(0, rcUse);
            assertNotNull(ModelEntries.get("lab"));
            assertEquals("qwen3.8-27b", ModelEntries.get("lab").model());
        } finally {
            System.setOut(oldOut);
        }
    }
}
