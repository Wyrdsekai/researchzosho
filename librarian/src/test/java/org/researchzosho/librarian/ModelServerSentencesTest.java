package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What `model install`, `model switch` and the upgrade print, read a line at a time: each line is a sentence, with a capital at its start
 * and a full stop at its end (2026-12-04: eight of them began in lower case, and three of those ended without a full stop). Each of the
 * eight is reached through the path that prints it, on a stand-in machine (macOS, whose server is a plain program, and Linux beside another
 * program's model server), and its words are held to the letter.
 */
class ModelServerSentencesTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Function<String, String> realLoaded = ModelServer.loaded;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final Map<String, Long> realSizes = new HashMap<>(ModelServer.sizes);
    final String realHome = System.getProperty("user.home");
    final Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    @TempDir Path home;
    final List<List<String>> ran = new ArrayList<>();
    final boolean[] started = {false};

    @BeforeEach void standIn() throws Exception {
        Path sys = Files.createTempDirectory(home, "sys");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        GuardFound.forget();
        ModelServer.SECOND_MS = 10;
        ModelServer.os = ModelServer.Os.macos;
        // a Mac with 16 GB of memory and no NVIDIA card; the proxy answers once its service is loaded, and the model answers
        ModelServer.runner = cmd -> {
            ran.add(cmd);
            String c = cmd.get(0), all = String.join(" ", cmd);
            if (all.contains("hw.memsize") || all.contains("MemTotal")) return new ModelServer.Result(0, 16L * 1073741824L + "\n");
            if (c.equals("nvidia-smi")) return new ModelServer.Result(127, "nvidia-smi: not found");
            if (c.equals("id")) return new ModelServer.Result(0, "501\n");
            if (c.equals("tar")) {
                try { Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1)); Files.createDirectories(into); Files.writeString(into.resolve(cmd.get(2).contains("llama-swap") ? "llama-swap" : "llama-server"), "x"); }
                catch (IOException e) { return new ModelServer.Result(1, e.toString()); }
                return new ModelServer.Result(0, "");
            }
            if (c.equals("launchctl") && cmd.get(1).equals("bootout")) started[0] = false;
            if (c.equals("launchctl") && cmd.get(1).equals("bootstrap") || c.equals("systemctl") && (cmd.contains("enable") || cmd.contains("restart"))) started[0] = true;
            if (c.equals("docker") && cmd.contains("info")) return new ModelServer.Result(0, "map[nvidia:{...} runc:{...}]");
            return new ModelServer.Result(0, "");
        };
        ModelServer.downloader = (url, dest) -> { Files.createDirectories(dest.getParent()); Files.writeString(dest, "x"); ModelServerTest.standsFor(dest); };
        ModelServer.health = base -> started[0];
        ModelServer.asker = new ModelServer.Asker() {
            @Override public String complete(String base, String model, int seconds) { return ""; }
            @Override public String embed(String base, int seconds) { return ""; }
            @Override public void rest(String base) { }
            @Override public String guard(String base, int seconds) { return ""; }
        };
        ModelServer.loaded = base -> {
            try { return "{\"running\":[{\"model\":\"" + ModelServer.readPlan(ModelServer.dir()).getOrDefault("name", "?") + "\",\"state\":\"ready\"},{\"model\":\"guard\",\"state\":\"ready\"}]}"; } catch (IOException e) { return ""; }
        };
    }

    @AfterEach void restore() {
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.downloader = realDownloader; ModelServer.health = realHealth; ModelServer.asker = realAsker; ModelServer.loaded = realLoaded;
        ModelServer.sums.clear(); ModelServer.sums.putAll(realSums); ModelServer.sizes.clear(); ModelServer.sizes.putAll(realSizes);
        ModelServer.SECOND_MS = 1000;
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        System.setProperty("user.home", realHome);
        Config.invalidate();
        GuardFound.forget();
    }

    /** Every line printed is a sentence: two spaces, a capital, and a full stop at its end. */
    static void sentences(String said) {
        assertFalse(said.isBlank(), "something was said");
        for (String line : said.split("\n")) assertTrue(line.matches("  [A-Z].*\\."), "a sentence, with a capital at its start and a full stop at its end: [" + line + "]\nin:\n" + said);
    }

    String models() { return home.resolve("models").toString(); }

    @Test
    void anInstallAndASwitchSaySentences() {
        var out = new ByteArrayOutputStream();
        assertEquals("qwen3.5-9b", ModelServer.install(null, "all", 10, false, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String said = out.toString(StandardCharsets.UTF_8);
        sentences(said);
        assertTrue(said.contains("\n  Downloading Qwen3-Embedding-0.6B-Q8_0.gguf (about 0.6 GB) into " + models() + ".\n"), said);
        assertTrue(said.contains("\n  The embeddings server (Qwen/Qwen3-Embedding-0.6B) comes up at the same address beside it and stays; search by meaning is on. `researchzosho rebuild` indexes what is already on the shelves with it.\n"), said);
        // `model switch`: the new model's download first
        out.reset();
        assertEquals("gemma-4-e4b", ModelServer.switchTo("gemma-4-e4b", new PrintStream(out, true, StandardCharsets.UTF_8)));
        said = out.toString(StandardCharsets.UTF_8);
        sentences(said);
        assertTrue(said.startsWith("  Downloading gemma-4-E4B-it-Q4_K_M.gguf (about 5 GB) into " + models() + ".\n"), said);
    }

    /** An install of the 9B as a release before the embeddings server wrote it on a Mac: its config, its launch agent, its plan. */
    Path oldMacInstall(int idleMinutes, String embedTag) throws IOException {
        Path dir = ModelServer.dir(); Files.createDirectories(dir);
        ModelServer.Row row = ModelServer.baseRow("qwen3.5-9b");
        Path file = home.resolve("models").resolve(row.file());
        Files.createDirectories(file.getParent()); Files.writeString(file, "x");
        var p = ModelServer.plan(ModelServer.Os.macos, row, file, dir, ModelServer.unitPath(ModelServer.Os.macos), "all", idleMinutes, false, embedTag);
        Files.writeString(dir.resolve("config.yaml"), p.configYaml());
        Files.createDirectories(p.unit().getParent()); Files.writeString(p.unit(), p.unitText());
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(row, file, "all", idleMinutes, false) + "chosen=suggested\n");
        Files.writeString(dir.resolve("previous"), "\n\n\n");
        started[0] = true;
        return dir;
    }

    @Test
    void theUpgradeThatAddsTheEmbeddingsServerSaysSentences() throws Exception {
        oldMacInstall(10, null);
        var out = new ByteArrayOutputStream();
        assertEquals("qwen3.5-9b", ModelServer.upgrade(new PrintStream(out, true, StandardCharsets.UTF_8), true, false));
        String said = out.toString(StandardCharsets.UTF_8);
        sentences(said);
        assertTrue(said.startsWith("  Downloading Qwen3-Embedding-0.6B-Q8_0.gguf (about 0.6 GB) into " + models() + ".\n"
                + "  The model server of this machine now carries the embeddings server (Qwen/Qwen3-Embedding-0.6B) beside the model at http://127.0.0.1:8211; search by meaning is on. `researchzosho rebuild` indexes what is already on the shelves with it.\n"), said);
    }

    @Test
    void theIdleRuleAndTheSlotRuleSaySentences() throws Exception {
        // an install from before 0.8.0 whose model idled out after the old 20 minutes
        Path dir = oldMacInstall(ModelServer.OLD_DEFAULT_IDLE_MINUTES, "llama");
        var out = new ByteArrayOutputStream();
        String y = Files.readString(dir.resolve("config.yaml"));
        assertEquals("qwen3.5-9b", ModelServer.idleRule(dir, dir.resolve("config.yaml"), y, new PrintStream(out, true, StandardCharsets.UTF_8)));
        sentences(out.toString(StandardCharsets.UTF_8));
        assertEquals("  The model server of this machine now lets the model go after 10 idle minutes and the embeddings model after 5; work that runs keeps them loaded.\n", out.toString(StandardCharsets.UTF_8));
        // gpt-oss-20b still on the slot an earlier release wrote for it (32768 tokens for two)
        ModelServer.Row oss = ModelServer.baseRow("gpt-oss-20b");
        Path file = home.resolve("models").resolve(oss.file());
        Files.writeString(dir.resolve("config.yaml"), ModelServer.plan(ModelServer.Os.macos, oss, file, dir, ModelServer.unitPath(ModelServer.Os.macos), "all", 10, false, "llama").configYaml().replace(" --parallel 1 ", " --parallel 2 "));
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(oss, file, "all", 10, false).replace("parallel=1", "parallel=2") + "chosen=suggested\n");
        out.reset();
        assertTrue(ModelServer.slotRule(dir, new PrintStream(out, true, StandardCharsets.UTF_8)));
        sentences(out.toString(StandardCharsets.UTF_8));
        assertEquals("  The model server of this machine now gives gpt-oss-20b 32768 tokens for a conversation, one at a time, so the chat's tools and a page fit.\n", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theIdleRuleBesideAnotherProgramsModelSaysASentence() throws Exception {
        // Linux, a folder two programs' installers write: the other one's model, this program's embeddings server beside it at an old idle time
        ModelServer.os = ModelServer.Os.linux;
        Path dir = ModelServer.dir(); Files.createDirectories(dir);
        ModelServer.Row oss = ModelServer.baseRow("gpt-oss-20b");
        var theirs = ModelServer.plan(ModelServer.Os.linux, oss, home.resolve("models").resolve(oss.file()), dir, home.resolve(".config/systemd/user/other-model.service"), "all", 10, false, "llama", "cuda");
        Files.writeString(dir.resolve("run.sh"), theirs.runScript().replace("--name " + ModelServer.CONTAINER, "--name other-model"));
        String y = ModelServer.withTtl(theirs.configYaml(), ModelServer.EMBED_NAME, 1200);
        Files.writeString(dir.resolve("config.yaml"), y);
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(oss, home.resolve("models").resolve(oss.file()), "all", 10, false));
        var out = new ByteArrayOutputStream();
        assertEquals("gpt-oss-20b", ModelServer.idleRule(dir, dir.resolve("config.yaml"), y, new PrintStream(out, true, StandardCharsets.UTF_8)));
        sentences(out.toString(StandardCharsets.UTF_8));
        assertEquals("  The embeddings server beside the model now stops after 5 idle minutes; work that runs keeps it loaded.\n", out.toString(StandardCharsets.UTF_8));
    }
}
