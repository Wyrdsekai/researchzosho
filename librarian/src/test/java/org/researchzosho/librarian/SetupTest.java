package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.researchzosho.Config;
import org.researchzosho.ModelChoice;
/** The setup conversation, driven end to end with a scripted person, a fake model server and fake acts. */
class SetupTest {

    static final class FakeProbe implements Setup.Probe {
        final String answering; final List<String> ids; boolean embeds;
        FakeProbe(String answering, List<String> ids, boolean embeds) { this.answering = answering; this.ids = ids; this.embeds = embeds; }
        @Override public List<String> models(String base, String key) { return base.equals(answering) ? ids : null; }
        @Override public String chat(String base, String model, String key) { return base.equals(answering) ? "ready" : "!nothing is answering at that address"; }
        @Override public boolean embeds(String base, String key) { return embeds && base.equals(answering); }
        final List<String> slotsAsked = new ArrayList<>();   // the address asked how many calls at once it answers: answered here, never by the machine
        @Override public ModelSlots.Plan slots(String base, String model) { slotsAsked.add(base); return ModelSlots.plan(base.equals(answering) ? 4 : 0, base.equals(answering) ? "llama.cpp says so" : "the model server did not answer; the usual numbers until it does"); }
        String searx = null; String braveKey = null;                 // what answers a search probe, if anything
        @Override public boolean searxng(String base) { return searx != null && base.equals(searx); }
        @Override public boolean brave(String key) { return braveKey != null && key.equals(braveKey); }
    }

    static final class FakeActs implements Setup.Acts {
        boolean scorers = false; int scorersInstalled = 0; String scorersResult = "ready";   // the scorers' step is offered only when a test turns it on
        double card = -1;   // the card's memory in GB: not known unless a test says, so the helpers' question is not asked
        @Override public double cardGb() { return card; }
        @Override public boolean offerScorers() { return scorers; }
        @Override public String installScorers(PrintStream out) { scorersInstalled++; out.println("  (the scorers' install, stood in)"); return scorersResult; }
        boolean claude = true; int installed = 0; List<String> mcpArgs;
        Set<String> hosts = null;                       // null: only claude, as before
        Map<String, List<String>> registered = new LinkedHashMap<>();
        boolean docker = false; String searxStarted = "!no docker"; String embedStarted = "!no docker"; int embedStarts = 0; boolean gpu = true;
        @Override public boolean haveDocker() { return docker; }
        @Override public boolean embedGpu() { return gpu; }
        @Override public String startSearxng(int port) { return searxStarted; }
        @Override public String startEmbed(int port) { embedStarts++; return embedStarted; }
        @Override public int installService(int port, PrintStream out) { installed++; out.println("installed (fake) on " + port); return 0; }
        @Override public boolean haveClaude() { return claude; }
        @Override public String claudeMcpAdd(List<String> args) { mcpArgs = new ArrayList<>(args); return "connected"; }
        @Override public boolean have(String command) { return hosts != null ? hosts.contains(command) : "claude".equals(command) && claude; }
        @Override public String register(String command, List<String> args) { registered.put(command, new ArrayList<>(args)); if ("claude".equals(command)) mcpArgs = new ArrayList<>(args); return "connected"; }
        @Override public String launcher() { return "/opt/rz/bin/researchzosho"; }
        String modelOffer = null; String modelServed = "!not on this machine";
        @Override public String modelOffer() { return modelOffer; }
        @Override public String modelServe(PrintStream out) { out.println("  (fake) installed"); return modelServed; }
    }

    private static String run(Path home, String script, Setup.Probe probe, FakeActs acts, boolean yes, boolean service, boolean claude) throws Exception {
        return run(home, script, probe, acts, yes, service, claude, Map.of());
    }

    /** As above, with settings made before setup runs, as a person's config file would hold them. */
    private static String run(Path home, String script, Setup.Probe probe, FakeActs acts, boolean yes, boolean service, boolean claude, Map<String, String> settings) throws Exception {
        String real = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        try {
            for (var e : settings.entrySet()) Config.set(e.getKey(), e.getValue());
            var out = new ByteArrayOutputStream();
            int rc = new Setup(new BufferedReader(new StringReader(script)), new PrintStream(out, true), probe, acts, yes).run(4649, service, claude);
            assertEquals(0, rc);
            return out.toString();
        } finally {
            System.setProperty("user.home", real);
            Config.invalidate();
        }
    }

    /** The translation's scorers are offered where they are missing, with the sizes said first, and set up on a yes; a small disk is said instead. */
    @Test
    void theScorersAreOfferedWithTheirSizesAndSetUpOnAYes(@TempDir Path home) throws Exception {
        var acts = new FakeActs(); acts.scorers = true;
        var free = TranslationScores.FREE; var metricx = TranslationScores.METRICX_INSTALL; var labseUp = TranslationScores.LABSE_UP; var docker = Searx.runner;
        try {
            // no LaBSE and no Docker on the machine setup runs on, whatever the machine the tests run on has
            TranslationScores.LABSE_UP = () -> false; Searx.runner = cmd -> new Searx.Result(1, "");
            TranslationScores.FREE = () -> 200L << 30;
            String out = run(home, "", new FakeProbe("http://localhost:11434", List.of("gemma3:27b"), true), acts, true, true, true);
            assertTrue(out.contains("A checked translation scores every line with LaBSE and MetricX-24. Set up LaBSE (") && out.contains(" and MetricX-24 (about 4.7 GB") && out.contains("now?"), "both are missing on a machine that has neither: " + out);
            assertTrue(out.contains("Setting them up; this takes minutes.") && out.contains("(the scorers' install, stood in)") && out.contains("Both scorers are ready."), out);
            assertEquals(1, acts.scorersInstalled);
            // a disk without the room: said, not done
            var acts2 = new FakeActs(); acts2.scorers = true;
            TranslationScores.FREE = () -> 3L << 30;
            String small = run(home.resolve("two"), "", new FakeProbe("http://localhost:11434", List.of("gemma3:27b"), true), acts2, true, true, true);
            assertTrue(small.contains("not set up: the disk has 3 GB free and they take about 16 GB.") && small.contains("researchzosho translate scorers install sets them up later"), small);
            assertEquals(0, acts2.scorersInstalled);
            // the setting off: not offered
            var acts3 = new FakeActs(); acts3.scorers = true;
            TranslationScores.FREE = () -> 200L << 30;
            String off = run(home.resolve("three"), "", new FakeProbe("http://localhost:11434", List.of("gemma3:27b"), true), acts3, true, true, true, Map.of("RESEARCHZOSHO_SCORERS", "off"));
            assertFalse(off.contains("MetricX-24"), off);
        } finally { TranslationScores.FREE = free; TranslationScores.METRICX_INSTALL = metricx; TranslationScores.LABSE_UP = labseUp; Searx.runner = docker; }
    }

    static FakeActs bigCard() { var a = new FakeActs(); a.card = 24; return a; }

    /** On a machine with no card worth the name, setup asks whether the heavy helpers run here; no, and a machine that serves them is named. */
    @Test
    void aMachineWithNoCardWorthTheNameIsAskedWhereTheHeavyHelpersRun(@TempDir Path home) throws Exception {
        String real = System.getProperty("user.home");
        var serves = Helpers.SERVES;
        System.setProperty("user.home", home.toString()); Config.invalidate();
        try {
            Helpers.SERVES = b -> b.equals("http://homebox:8217") ? Map.of("metricx", "google/metricx-24-hybrid-large-v2p6 on cuda", "labse", "sentence-transformers/LaBSE") : null;
            var acts = new FakeActs(); acts.card = 0;
            var out = new ByteArrayOutputStream();
            new Setup(new BufferedReader(new StringReader("n\nhttp://homebox:8217\nour words\n")), new PrintStream(out, true), new FakeProbe("", List.of(), false), acts, false).helpersStep();
            String said = out.toString();
            assertTrue(said.contains("This machine has no graphics card. The heavy helpers (MetricX-24 and LaBSE"), said);
            assertTrue(said.contains("It serves labse, metricx; none of them runs here."), said);
            assertEquals("off", Config.get(Helpers.LOCAL)); assertEquals("http://homebox:8217", Config.get(Helpers.HELPERS)); assertEquals("our words", Config.get(Helpers.SECRET_NAME));
            // asked once: with the answer set, setup says nothing more of it
            out.reset();
            new Setup(new BufferedReader(new StringReader("")), new PrintStream(out, true), new FakeProbe("", List.of(), false), acts, false).helpersStep();
            assertEquals("", out.toString());
            // a card with room, or one not known: not asked
            Config.set(Helpers.LOCAL, "");
            new Setup(new BufferedReader(new StringReader("")), new PrintStream(out, true), new FakeProbe("", List.of(), false), bigCard(), false).helpersStep();
            new Setup(new BufferedReader(new StringReader("")), new PrintStream(out, true), new FakeProbe("", List.of(), false), new FakeActs(), false).helpersStep();
            assertEquals("", out.toString());
            // yes, run them here: the setting says on, nothing else is asked
            new Setup(new BufferedReader(new StringReader("y\n")), new PrintStream(out, true), new FakeProbe("", List.of(), false), acts, false).helpersStep();
            assertEquals("on", Config.get(Helpers.LOCAL));
        } finally { Helpers.SERVES = serves; Helpers.forget(); System.setProperty("user.home", real); Config.invalidate(); }
    }

    @Test
    void theDefaultsAloneMakeAWorkingLibraryWithAFoundModel(@TempDir Path home) throws Exception {
        var acts = new FakeActs();
        String out = run(home, "", new FakeProbe("http://localhost:11434", List.of("gemma3:27b", "qwen3"), true), acts, true, true, true);
        assertTrue(out.contains("Made a new library at " + home.resolve("researchzosho-library")), out);
        assertTrue(Files.isDirectory(home.resolve("researchzosho-library").resolve("catalog")));
        assertTrue(out.contains("Found a model server at http://localhost:11434 offering gemma3:27b, qwen3."), out);
        assertTrue(out.contains("it answered: \"ready\""), out);
        assertTrue(out.contains("Search by meaning is on"), out);
        assertEquals(1, acts.installed, "the service was installed by default");
        assertNotNull(acts.mcpArgs, "Claude Code was connected");
        assertTrue(acts.mcpArgs.contains("--transport") && acts.mcpArgs.contains("http") && acts.mcpArgs.stream().anyMatch(a -> a.startsWith("Authorization: Bearer ")), acts.mcpArgs.toString());
        String cfg = Files.readString(home.resolve(".researchzosho").resolve("config"));
        assertTrue(cfg.contains("drive = http://localhost:11434") && cfg.contains("model = gemma3:27b") && cfg.contains("embed = http://localhost:11434"), cfg);
        assertTrue(cfg.contains("library = " + home.resolve("researchzosho-library")), cfg);
        // the reader Claude Code got is on the list with write access
        var store = new LibraryStore(home.resolve("researchzosho-library"));
        assertTrue(Patrons.load(store).listed().stream().anyMatch(e -> e.level() == Patrons.Level.write), "a writer was listed for Claude Code");
        assertTrue(out.contains("Done. Your settings are in"), out);
    }

    @Test
    void aPersonCanNameARentedModelAndSkipTheService(@TempDir Path home) throws Exception {
        var acts = new FakeActs(); acts.claude = false;
        // nothing local answers; the person names a hosted server, gives a key, declines the service
        String script = String.join("\n", List.of(
                home.resolve("mylib").toString(),        // where the library lives
                "",                                       // its name: the folder's
                "https://api.example.com",                // the server
                "sk-test-123",                            // the key
                "big-model",                              // which model
                "",                                       // no web search backend
                "",                                       // no Podcast Index key
                "",                                       // the country: the machine's own
                "",                                       // no embeddings server
                "n"                                       // no service
        )) + "\n";
        String out = run(home, script, new FakeProbe("https://api.example.com", List.of(), false), acts, false, true, true);
        assertTrue(out.contains("No model server was found on the usual local ports."), out);
        assertTrue(out.contains("it answered: \"ready\""), out);
        assertTrue(out.contains("Search is by words."), out);
        assertEquals(0, acts.installed);
        assertNull(acts.mcpArgs, "no claude on this machine: never offered");
        String cfg = Files.readString(home.resolve(".researchzosho").resolve("config"));
        assertTrue(cfg.contains("drive = https://api.example.com") && cfg.contains("api.key = sk-test-123") && cfg.contains("model = big-model") && cfg.contains("embed = off"), cfg);
        assertTrue(Files.isDirectory(home.resolve("mylib").resolve("catalog")));
    }

    @Test
    void theFirstDocumentIsShelvedAndTheFirstQuestionAnswered(@TempDir Path home) throws Exception {
        Path doc = home.resolve("lead.txt");
        Files.writeString(doc, "Lead paint was banned for residential use in the United States in 1978.");
        var acts = new FakeActs(); acts.claude = false;
        String script = String.join("\n", List.of("", "", "", "", "", "", "", "n", doc.toString(), "when was lead paint banned")) + "\n";   // location, name, model, search, podcast key, country, embeddings, service, document, question
        String out = run(home, script, new FakeProbe("http://localhost:8080", List.of("m"), false), acts, false, true, true);
        assertTrue(out.contains("Shelved lead.txt."), out.substring(Math.max(0, out.length() - 900)));
        assertTrue(out.contains("1978"), "the first answer shows the document: " + out.substring(Math.max(0, out.length() - 900)));
    }

    @Test
    void withNoModelAnywhereSetupStillFinishesAndSaysWhatWaits(@TempDir Path home) throws Exception {
        var acts = new FakeActs(); acts.claude = true;
        String out = run(home, "", new FakeProbe("http://nowhere", List.of(), false), acts, true, false, true);
        assertTrue(out.contains("research runs wait for one"), out);
        assertNotNull(acts.mcpArgs);
        assertTrue(acts.mcpArgs.contains("--") && acts.mcpArgs.contains("/opt/rz/bin/researchzosho"), "no service: Claude Code gets the library over stdio: " + acts.mcpArgs);
        String cfg = Files.readString(home.resolve(".researchzosho").resolve("config"));
        assertFalse(cfg.contains("drive ="), "nothing was written for a drive that was never named: " + cfg);
    }

    @Test
    void codexAndGeminiAreConnectedTooWhenTheyAreInstalled(@TempDir Path home) throws Exception {
        var acts = new FakeActs(); acts.hosts = Set.of("claude", "codex", "gemini");
        String out = run(home, "", new FakeProbe("http://localhost:11434", List.of("m"), true), acts, true, true, true);
        assertTrue(out.contains("Claude Code is connected") && out.contains("Codex is connected") && out.contains("Gemini CLI is connected"), out);
        assertTrue(acts.registered.get("claude").contains("--transport") && acts.registered.get("claude").contains("http"), "the service is on: Claude Code goes over HTTP with a token: " + acts.registered.get("claude"));
        assertEquals(List.of("mcp", "add", "librarian", "--", "/opt/rz/bin/researchzosho", "mcp"), acts.registered.get("codex"), "codex over stdio");
        assertTrue(acts.registered.get("gemini").contains("-t") && acts.registered.get("gemini").contains("http") && acts.registered.get("gemini").stream().anyMatch(a -> a.startsWith("Authorization: Bearer ")), acts.registered.get("gemini").toString());
        assertTrue(out.contains("Other programs."), "and the lines any other MCP program needs are printed");
    }

    @Test
    void webSearchWalksTheLadderBraveThenSearxngThenTheFallback(@TempDir Path home) throws Exception {
        var probe = new FakeProbe("http://localhost:11434", List.of("m"), false);
        var acts = new FakeActs();
        String out = run(home, "", probe, acts, true, true, true);                 // no key, no SearXNG, no docker
        assertTrue(out.contains("Paste a Brave API key"), "Brave is asked for first: " + out);
        assertTrue(out.contains("Web search will use the built-in fallback: Wikipedia plus the papers"), out);
        probe.searx = "http://localhost:8888";
        out = run(home, "", probe, acts, true, true, true);
        assertTrue(out.contains("SearXNG answers at http://localhost:8888: web search goes through it."), out);
        assertFalse(out.contains("built-in fallback"), "with SearXNG the fallback is not mentioned");
        probe.searx = null; acts.docker = true; acts.searxStarted = "http://127.0.0.1:8888";
        out = run(home, "", probe, acts, true, true, true);
        assertTrue(out.contains("Starting SearXNG… it answers at http://127.0.0.1:8888."), "docker is offered and taken by default: " + out);
        Files.createDirectories(home.resolve(".researchzosho"));
        Files.writeString(home.resolve(".researchzosho").resolve("config"), "RESEARCHZOSHO_BRAVE_KEY = BSA-test\n");
        probe.braveKey = "BSA-test"; probe.searx = "http://localhost:8888";
        out = run(home, "", probe, acts, true, true, true);
        assertTrue(out.contains("the Brave Search API key you have works") && out.contains("the fallback behind Brave"), out);
    }

    @Test
    void withDockerAndNoEmbedderTheWizardOffersToStartOne(@TempDir Path home) throws Exception {
        // the model server does not embed; Docker is here: the offer, taken by the default answer
        var acts = new FakeActs(); acts.docker = true; acts.embedStarted = "http://127.0.0.1:" + Embed.DEFAULT_PORT;
        String out = run(home, "", new FakeProbe("http://localhost:11434", List.of("qwen3"), false), acts, true, false, false);
        assertTrue(out.contains("Start an embeddings server with Docker"), out);
        assertEquals(1, acts.embedStarts);
        assertTrue(out.contains("Search by meaning is on"), out);
        String cfg = Files.readString(home.resolve(".researchzosho").resolve("config"));
        assertTrue(cfg.contains("embed = http://127.0.0.1:" + Embed.DEFAULT_PORT), cfg);
        // Docker there but the start fails: the address question, and words only when it is left blank
        acts = new FakeActs(); acts.docker = true; acts.embedStarted = "!docker: no space left";
        out = run(home.resolve("b"), "", new FakeProbe("http://localhost:11434", List.of("qwen3"), false), acts, true, false, false);
        assertTrue(out.contains("no: docker: no space left") && out.contains("Search is by words"), out);
        // Docker but no GPU: no offer either — the CPU image is too slow to offer unasked
        acts = new FakeActs(); acts.docker = true; acts.gpu = false;
        out = run(home.resolve("d"), "", new FakeProbe("http://localhost:11434", List.of("qwen3"), false), acts, true, false, false);
        assertFalse(out.contains("Start an embeddings server with Docker"), out);
        assertEquals(0, acts.embedStarts);
        // no Docker: no offer, the address question as before
        acts = new FakeActs();
        out = run(home.resolve("c"), "", new FakeProbe("http://localhost:11434", List.of("qwen3"), false), acts, true, false, false);
        assertFalse(out.contains("Start an embeddings server with Docker"), out);
        assertEquals(0, acts.embedStarts);
        assertTrue(out.contains("Search is by words"), out);
    }

    @Test
    void theMeasuredModelTableAnswersByCard() {
        // the tier is the model `model install` sets up on a card of that size with nothing else on it (the sizes measured 2026-12-03)
        assertEquals("Qwen3.8-27B at 4-bit: from 22.6 GB free on the graphics card", Models.tierFor(48).card());
        assertEquals("gpt-oss-20b: from 15.3 GB free on the graphics card", Models.tierFor(16).card());
        assertEquals("gpt-oss-20b: from 15.3 GB free on the graphics card", Models.tierFor(15.996).card(), "a 16 GB card reports 15,996 MB");
        assertEquals("Qwen3.8-27B at 4-bit: from 22.6 GB free on the graphics card", Models.tierFor(23.4).card(), "23.4 GB holds the 27B for two requests at once beside the embeddings server");
        assertEquals("gpt-oss-20b: from 15.3 GB free on the graphics card", Models.tierFor(20).card(), "the 27B is not offered for one request at a time, which 20 GB would hold");
        assertEquals("Qwen3.5 9B at 4-bit: from 8.6 GB free on the graphics card", Models.tierFor(12).card());
        assertEquals("Gemma 4 E4B at 4-bit: from 4.8 GB free on the graphics card", Models.tierFor(6).card(), "beside the embeddings server only Gemma 4 E2B fits a 6 GB card, so it gives way to E4B");
        assertEquals("Gemma 4 E2B at 4-bit: from 2.9 GB free on the graphics card", Models.tierFor(4.7).card(), "4.7 GB does not hold E4B even alone (4.8), so E2B stays beside the embeddings server");
        assertEquals("Gemma 4 E2B at 4-bit: from 2.9 GB free on the graphics card", Models.tierFor(3).card(), "the embeddings server gives way");
        assertNull(Models.tierFor(2));
        assertNull(Models.tierFor(1));
        String s = Models.describe(16);
        assertTrue(s.contains("gpt-oss-20b") && s.contains("Gemma 4 26B-A4B") && s.contains("http://127.0.0.1:8080"), s);
        assertTrue(Models.describe(0).contains("No GPU with memory of its own"), Models.describe(0));
        assertTrue(Models.describe(1).contains("hosted model server"), Models.describe(1));
        assertTrue(Models.describeAll().contains("not recommended"));
    }

    @Test
    void setupRunTwiceListsOneWriterPerProgram(@TempDir Path home) throws Exception {
        run(home, "", new FakeProbe("http://localhost:11434", List.of("gemma3:27b"), true), new FakeActs(), true, true, true);
        run(home, "", new FakeProbe("http://localhost:11434", List.of("gemma3:27b"), true), new FakeActs(), true, true, true);
        var store = new LibraryStore(home.resolve("researchzosho-library"));
        long claude = Patrons.load(store).listed().stream().filter(e -> e.name().endsWith("(Claude Code)")).count();
        assertEquals(1, claude, "one identity per machine and program, however often setup runs: " + Patrons.load(store).listed());
        assertEquals(Patrons.localDid("claude", "me"), Patrons.localDid("claude", "me"));
        assertTrue(Patrons.localDid("claude", "me").matches("did:key:local-claude-[0-9a-f]{12}"), Patrons.localDid("claude", "me"));
        assertNotEquals(Patrons.localDid("claude", "me"), Patrons.localDid("gemini", "me"));
    }

    @Test
    void withNoServerFoundSetupOffersToServeTheModelOnThisMachine(@TempDir Path home) throws Exception {
        var acts = new FakeActs();
        acts.modelOffer = "Serve gpt-oss-20b on this machine on demand: it downloads once (about 14 GB), starts when a run needs it, and stops after 20 idle minutes.";
        acts.modelServed = "gpt-oss-20b";
        String out = run(home, "", new FakeProbe("http://nowhere", List.of(), false), acts, true, false, false);
        assertTrue(out.contains("Serve gpt-oss-20b on this machine on demand"), out);
        String cfg = Files.readString(home.resolve(".researchzosho").resolve("config"));
        assertTrue(cfg.contains("drive = http://127.0.0.1:8211") && cfg.contains("model = gpt-oss-20b"), cfg);
        assertFalse(out.contains("Where is your model server?"), "the address question is skipped once the machine serves it: " + out);
    }

    /** A server as llama-swap lists it: alphabetical, so the embedding model is first. Only the chat model answers a chat request. */
    static final class TwoModelProbe implements Setup.Probe {
        final List<String> asked = new ArrayList<>();
        @Override public List<String> models(String base, String key) { return base.equals("http://localhost:8080") ? List.of("embed", "qwen3.8-27b") : null; }
        @Override public String chat(String base, String model, String key) { asked.add(model); return model.equals("qwen3.8-27b") ? "ready" : "!the server answered 404"; }
        @Override public boolean embeds(String base, String key) { return false; }
        @Override public ModelSlots.Plan slots(String base, String model) { return ModelSlots.plan(4, "llama.cpp says so"); }
    }

    @Test
    void enterNeverKeepsTheEmbeddingModelThatTheServerListsFirst(@TempDir Path home) throws Exception {
        var probe = new TwoModelProbe();
        String out = run(home, "", probe, new FakeActs(), true, false, false);                 // --yes: every default
        assertTrue(out.contains("This server has 2 models. Pick the one the library should think with. It has to be a chat model"), out);
        assertTrue(out.contains("1. embed") && out.contains("looks like an embedding or ranking model: it cannot chat"), out);
        assertTrue(out.contains("Which one? (number or name) [qwen3.8-27b]"), out);
        assertEquals(List.of("qwen3.8-27b"), probe.asked);
        assertTrue(Files.readString(home.resolve(".researchzosho").resolve("config")).contains("qwen3.8-27b") && !Files.readString(home.resolve(".researchzosho").resolve("config")).matches("(?s).*model\\s*=\\s*embed.*"), Files.readString(home.resolve(".researchzosho").resolve("config")));
    }

    @Test
    void aModelThatDoesNotAnswerIsNotKeptAndThePersonIsAskedAgain(@TempDir Path home) throws Exception {
        var probe = new TwoModelProbe();
        String script = String.join("\n", List.of("", "", "", "1", "", "", "", "", "", "")) + "\n";      // location, name, use the server, then number 1: embed
        String out = run(home, script, probe, new FakeActs(), false, false, false);
        assertTrue(out.contains("Asking embed to say hello… no: the server answered 404."), out);
        assertTrue(out.contains("embed did not answer a chat request, so it is not kept. Pick another."), out);
        assertEquals(List.of("embed", "qwen3.8-27b"), probe.asked);
        assertTrue(Files.readString(home.resolve(".researchzosho").resolve("config")).contains("qwen3.8-27b"), Files.readString(home.resolve(".researchzosho").resolve("config")));
    }

    @Test
    void anAddressPastedWithItsV1IsTheSameServer() {
        for (String pasted : List.of("https://api.openai.com/v1", "https://api.openai.com/v1/", "https://api.openai.com/v1/chat/completions", "https://api.openai.com/v1/embeddings", "https://api.openai.com"))
            assertEquals("https://api.openai.com", Config.driveBase(pasted), pasted);
        assertEquals("http://localhost:11434", Config.driveBase("http://localhost:11434/"));
        assertEquals("https://host/v1beta", Config.driveBase("https://host/v1beta"));
        assertEquals("none", Config.driveBase("none"));
        assertTrue(ModelChoice.looksUnableToChat("Qwen/Qwen3-Embedding-0.6B") && !ModelChoice.looksUnableToChat("qwen3.8-27b"));
    }

    @Test
    void theHelloTestReadsAReasoningModelAsAnswered() {
        assertEquals("ready", Setup.helloReply("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\" ready \"}}]}"));
        String thought = Setup.helloReply("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"The user wants the word ready. I should\"}}]}");
        assertTrue(thought.startsWith("(it answered"), thought);
        String empty = Setup.helloReply("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"}}]}");
        assertTrue(empty.startsWith("!the server answered but said nothing") && empty.contains("the address works"), empty);
    }
}
