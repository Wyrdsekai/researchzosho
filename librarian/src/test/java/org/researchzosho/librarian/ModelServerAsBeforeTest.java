package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The machines whose set-up the measured sizes do not change, pinned to the letter: a 20 GB card with 16 and with 64 GB of RAM (the 27B
 * is not offered for one request at a time, so the card keeps gpt-oss-20b with the guard, and the 35B for two requests), and the machines
 * whose model memory is a share of their RAM, where the choice stays the one of before (a Mac of 16, 24, 36 and 64 GB; Windows without an
 * NVIDIA card with 13 and 16 GB of RAM). The expected text is what the code before the sizes change wrote and said on the same stand-in
 * machine (2026-12-03), kept under models-before-sizes/: its date and the guard's share of the card, a measured number that changed
 * (2.2 GB then, 2.3 GB now), are written TODAY and GUARD there; the plan may carry the new lines beside its old ones (setting=, placement=).
 * Two later changes are in the said text (2026-12-04): two lines begin with a capital, and one ends with a full stop now; and the Mac and
 * Windows installs ask the model for a first answer before "Done.", in a line of their own.
 */
class ModelServerAsBeforeTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final ModelServer.Detacher realDetach = ModelServer.detach;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Function<String, String> realLoaded = ModelServer.loaded;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final Map<String, Long> realSizes = new HashMap<>(ModelServer.sizes);
    final String realHome = System.getProperty("user.home");
    final Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    @TempDir Path root;

    @BeforeEach void quiet() { ModelServer.SECOND_MS = 10; GuardFound.forget(); }

    @AfterEach void restore() {
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.downloader = realDownloader; ModelServer.detach = realDetach;
        ModelServer.health = realHealth; ModelServer.asker = realAsker; ModelServer.loaded = realLoaded;
        ModelServer.sums.clear(); ModelServer.sums.putAll(realSums); ModelServer.sizes.clear(); ModelServer.sizes.putAll(realSizes);
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        System.setProperty("user.home", realHome); Config.invalidate();
        ModelServer.SECOND_MS = 1000;
        GuardFound.forget();
    }

    /**
     * `model install` on a stand-in machine: its system, its NVIDIA card's memory (0 for none), its RAM. What it returned, said and wrote,
     * in the form the pins are kept in, with the scratch home written /home/user.
     */
    String installOn(ModelServer.Os os, int cardMiB, long ramGb) throws Exception {
        Path home = Files.createTempDirectory(root, "home");
        Path sys = Files.createTempDirectory(home, "sys");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        GuardFound.forget();
        boolean[] started = {false};
        Map<String, String> networks = new HashMap<>();
        ModelServer.os = os;
        ModelServer.runner = cmd -> {
            String c = cmd.get(0), all = String.join(" ", cmd);
            if (c.equals("ip")) {
                StringBuilder b = new StringBuilder("default via 192.168.1.1 dev eth0 proto dhcp src 192.168.1.20 metric 100\n192.168.1.0/24 dev eth0 proto kernel scope link src 192.168.1.20\n");
                networks.forEach((n, net) -> b.append(net.split(" ")[1]).append(" dev br-6bd65cf20e25 proto kernel scope link src 172.16.211.1 linkdown\n"));
                return new ModelServer.Result(0, b.toString());
            }
            if (all.contains("MemTotal") || all.contains("hw.memsize") || all.contains("TotalPhysicalMemory")) return new ModelServer.Result(0, ramGb * 1073741824L + "\n");
            if (all.contains("NumberOfCores") || all.contains("physicalcpu")) return new ModelServer.Result(0, "8\n");
            if (c.equals("nvidia-smi")) {
                if (cardMiB == 0) return new ModelServer.Result(127, "nvidia-smi: not found");
                return new ModelServer.Result(0, all.contains("compute_cap") ? "8.9\n" : all.contains("name,") ? "NVIDIA card, " + cardMiB + "\n" : cardMiB + "\n");
            }
            if (c.startsWith("tar")) {
                try {
                    Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1)); Files.createDirectories(into);
                    boolean win = os == ModelServer.Os.windows;
                    Files.writeString(into.resolve(cmd.get(2).contains("llama-swap") ? (win ? "llama-swap.exe" : "llama-swap") : (win ? "llama-server.exe" : "llama-server")), "x");
                } catch (IOException e) { return new ModelServer.Result(1, e.toString()); }
                return new ModelServer.Result(0, "");
            }
            if (c.equals("id")) return new ModelServer.Result(0, "501\n");
            if (c.equals("systemctl") || c.equals("launchctl") || c.equals("schtasks")) {
                if (cmd.contains("enable") || cmd.contains("restart") || cmd.contains("bootstrap")) started[0] = true;
                return new ModelServer.Result(0, cmd.contains("is-active") ? "active\n" : "");
            }
            if (!c.equals("docker")) return new ModelServer.Result(0, "");
            String verb = cmd.get(1);
            if (verb.equals("info")) return new ModelServer.Result(0, "map[nvidia:{...} runc:{...}]");
            if (verb.equals("network")) {
                String op = cmd.get(2);
                if (op.equals("inspect")) { String have = networks.get(cmd.get(3)); return have == null ? new ModelServer.Result(1, "not found\n") : new ModelServer.Result(0, (all.contains(".IPAM") ? have : have.split(" ")[0]) + "\n"); }
                if (op.equals("create")) { networks.put(cmd.get(cmd.size() - 1), "true " + cmd.get(cmd.indexOf("--subnet") + 1)); return new ModelServer.Result(0, "6bd65cf20e25\n"); }
                if (op.equals("rm")) return new ModelServer.Result(networks.remove(cmd.get(3)) != null ? 0 : 1, "");
            }
            if (verb.equals("image")) return new ModelServer.Result(0, "sha256:abc\n");
            if (verb.equals("run") && cmd.contains("--entrypoint")) return new ModelServer.Result(0, "13.33.109.46");
            if (verb.equals("exec") && cmd.contains("curl")) return new ModelServer.Result(7, "curl: (7) Failed to connect\n");
            if (verb.equals("exec") && cmd.contains("getent")) return new ModelServer.Result(2, "");
            return new ModelServer.Result(0, "");
        };
        ModelServer.detach = cmd -> { if (cmd.contains("-File")) started[0] = true; };
        ModelServer.downloader = (url, dest) -> { Files.createDirectories(dest.getParent()); Files.writeString(dest, "x"); ModelServerTest.standsFor(dest); };
        ModelServer.health = base -> started[0];
        ModelServer.loaded = base -> {
            try { return "{\"running\":[{\"model\":\"" + ModelServer.readPlan(ModelServer.dir()).getOrDefault("name", "?") + "\",\"state\":\"ready\"},{\"model\":\"guard\",\"state\":\"ready\"}]}"; } catch (IOException e) { return ""; }
        };
        ModelServer.asker = new ModelServer.Asker() {
            @Override public String complete(String base, String model, int seconds) { return ""; }
            @Override public String embed(String base, int seconds) { return ""; }
            @Override public void rest(String base) { }
            @Override public String guard(String base, int seconds) { return ""; }
        };
        var out = new ByteArrayOutputStream();
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(out, true, StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder("RESULT<<" + r + ">>\nSAID<<" + out.toString(StandardCharsets.UTF_8) + ">>\n");
        for (String f : List.of("config.yaml", "run.sh", "run-embed.sh", "run-guard.sh", "plan.properties", "guard.properties", "previous", "start.ps1"))
            if (Files.isRegularFile(ModelServer.dir().resolve(f))) b.append("FILE ").append(f).append("<<").append(Files.readString(ModelServer.dir().resolve(f))).append(">>\n");
        Path unit = ModelServer.unitPath(os);
        if (Files.isRegularFile(unit) && !unit.getFileName().toString().equals("start.ps1")) b.append("FILE unit<<").append(Files.readString(unit)).append(">>\n");
        return b.toString().replace(home.toString(), "/home/user")
                .replace("_tried=" + LocalDate.now(), "_tried=TODAY")
                .replaceAll("and \\d\\.\\d GB of the card", "and GUARD GB of the card").replaceAll("it needs about \\d\\.\\d GB\\)", "it needs about GUARD GB)")
                .replaceAll("(?m)^(setting|placement)=.*\\n", "");
    }

    static String before(String name) throws IOException {
        try (InputStream in = ModelServerAsBeforeTest.class.getResourceAsStream("/org/researchzosho/librarian/models-before-sizes/" + name + ".txt")) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void a20GbCardGetsExactlyWhatItGotBefore() throws Exception {
        // 16 GB of RAM: gpt-oss-20b for one request, its guard beside it (the 27B for two requests needs 23,129 MiB of 20,480 with the
        // embeddings server and the head room, and it is not offered for one); 64 GB: the 35B for two requests, 26 of its 40 layers on the card
        assertEquals(before("linux-20gb-16"), installOn(ModelServer.Os.linux, 20_480, 16));
        assertEquals(before("linux-20gb-64"), installOn(ModelServer.Os.linux, 20_480, 64));
    }

    @Test
    void aMacGetsExactlyWhatItGotBefore() throws Exception {
        // seven tenths of its memory: 11, 16, 25 and 44 GB; the 9B with the guard, gpt-oss-20b, the 27B for four requests, and that with the guard
        for (int ram : new int[]{16, 24, 36, 64}) assertEquals(before("mac-" + ram), installOn(ModelServer.Os.macos, 0, ram), "a Mac of " + ram + " GB");
    }

    @Test
    void windowsWithoutAnNvidiaCardGetsExactlyWhatItGotBefore() throws Exception {
        // the program reads the processor it runs on, and Windows is set up on x64 only (as ModelServerTest's Windows install assumes)
        Assumptions.assumeTrue(System.getProperty("os.arch", "").contains("64") && !System.getProperty("os.arch", "").contains("aarch"), "the Windows path is x64");
        // half its RAM: 6 and 8 GB; Gemma 4 E4B and the 9B, each for one request
        for (int ram : new int[]{13, 16}) assertEquals(before("windows-" + ram), installOn(ModelServer.Os.windows, 0, ram), "Windows with " + ram + " GB of RAM");
    }
}
