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
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which model a card is offered, at which settings. A stand-in answers for the machine: the card's whole memory and what is free of it,
 * its kind (the compute capability), the RAM, docker, systemd, the proxy and the models; nothing runs and nothing is fetched.
 */
class ModelServerSizesTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Function<String, String> realLoaded = ModelServer.loaded;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final Map<String, Long> realSizes = new HashMap<>(ModelServer.sizes);
    final String realHome = System.getProperty("user.home");
    Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    static final String ROUTES = "default via 192.168.1.1 dev eth0 proto dhcp src 192.168.1.20 metric 100\n192.168.1.0/24 dev eth0 proto kernel scope link src 192.168.1.20\n";

    @TempDir Path home;

    /** The machine: its card, what is free of it and who holds the rest, its RAM, Docker's networks, what the models answer. */
    final class Machine {
        final List<List<String>> ran = new CopyOnWriteArrayList<>();
        final Map<String, String> networks = new LinkedHashMap<>();
        final List<String> fetched = new CopyOnWriteArrayList<>(), asked = new CopyOnWriteArrayList<>();
        int cardMiB = 49_140, freeMiB = 49_140;          // a 48 GB card with nothing on it
        long ramGb = 64;
        String computeCap = "8.9";
        /** This program's own containers on the card: the name, its process's number, the memory that process holds. */
        final Map<String, long[]> own = new LinkedHashMap<>();
        boolean started;
        volatile String guardSays = "", modelSays = "";

        ModelServer.Result run(List<String> cmd) {
            ran.add(cmd);
            String c = cmd.get(0), all = String.join(" ", cmd);
            if (c.equals("ip")) {
                StringBuilder b = new StringBuilder(ROUTES);
                networks.forEach((name, net) -> { String subnet = net.split(" ")[1]; b.append(subnet).append(" dev br-6bd65cf20e25 proto kernel scope link src ").append(subnet.replaceFirst("\\.\\d+/\\d+$", ".1")).append(" linkdown\n"); });
                return new ModelServer.Result(0, b.toString());
            }
            if (c.equals("sh") && all.contains("MemTotal")) return new ModelServer.Result(0, ramGb * 1073741824L + "\n");
            if (c.equals("nvidia-smi")) {
                if (all.contains("compute_cap")) return new ModelServer.Result(0, computeCap + "\n");
                if (all.contains("name,")) return new ModelServer.Result(0, "NVIDIA card, " + cardMiB + "\n");
                if (all.contains("memory.free")) return new ModelServer.Result(0, freeMiB + "\n");
                if (all.contains("compute-apps")) {
                    StringBuilder b = new StringBuilder("4242, 600\n");   // another program's process on the card
                    own.values().forEach(p -> b.append(p[0]).append(", ").append(p[1]).append('\n'));
                    return new ModelServer.Result(0, b.toString());
                }
                return new ModelServer.Result(0, cardMiB + "\n");
            }
            if (c.equals("tar")) {
                try { Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1)); Files.createDirectories(into); Files.writeString(into.resolve("llama-swap"), "x"); } catch (IOException e) { return new ModelServer.Result(1, e.toString()); }
                return new ModelServer.Result(0, "");
            }
            if (c.equals("systemctl")) {
                if (cmd.contains("enable") || cmd.contains("restart")) started = true;
                if (cmd.contains("disable")) started = false;
                return new ModelServer.Result(0, cmd.contains("is-active") ? "active\n" : "");
            }
            if (!c.equals("docker")) return new ModelServer.Result(0, "");
            String verb = cmd.get(1);
            if (verb.equals("info")) return new ModelServer.Result(0, "map[nvidia:{...} runc:{...}]");
            if (verb.equals("inspect")) {   // docker inspect -f {{.State.Pid}} <container>: its process, 0 when it does not run
                long[] p = own.get(cmd.get(cmd.size() - 1));
                return p == null ? new ModelServer.Result(1, "Error: No such object: " + cmd.get(cmd.size() - 1) + "\n") : new ModelServer.Result(0, p[0] + "\n");
            }
            if (verb.equals("network")) {
                String op = cmd.get(2);
                if (op.equals("inspect")) { String have = networks.get(cmd.get(3)); return have == null ? new ModelServer.Result(1, "not found\n") : new ModelServer.Result(0, (all.contains(".IPAM") ? have : have.split(" ")[0]) + "\n"); }
                if (op.equals("create")) { networks.put(cmd.get(cmd.size() - 1), cmd.contains("--internal") + " " + cmd.get(cmd.indexOf("--subnet") + 1)); return new ModelServer.Result(0, "6bd65cf20e25\n"); }
                if (op.equals("rm")) return new ModelServer.Result(networks.remove(cmd.get(3)) != null ? 0 : 1, "");
            }
            if (verb.equals("image")) return new ModelServer.Result(0, "sha256:abc\n");
            if (verb.equals("run") && cmd.contains("--entrypoint")) return new ModelServer.Result(0, "13.33.109.46");
            if (verb.equals("exec") && cmd.contains("curl")) return new ModelServer.Result(7, "curl: (7) Failed to connect to 13.33.109.46 port 443 after 0 ms: Couldn't connect to server\n");
            if (verb.equals("exec") && cmd.contains("getent")) return new ModelServer.Result(2, "");
            return new ModelServer.Result(0, "");
        }

        void install() {
            ModelServer.os = ModelServer.Os.linux;
            ModelServer.runner = this::run;
            ModelServer.downloader = (url, dest) -> { fetched.add(url); Files.createDirectories(dest.getParent()); Files.writeString(dest, "x"); ModelServerTest.standsFor(dest); };
            ModelServer.health = base -> started;
            ModelServer.loaded = base -> "{\"running\":[{\"model\":\"" + chat() + "\",\"state\":\"ready\"},{\"model\":\"guard\",\"state\":\"ready\"}]}";
            ModelServer.asker = new ModelServer.Asker() {
                @Override public String complete(String base, String model, int seconds) { asked.add("complete " + model); return modelSays; }
                @Override public String embed(String base, int seconds) { asked.add("embed"); return ""; }
                @Override public void rest(String base) { asked.add("rest"); }
                @Override public String guard(String base, int seconds) { asked.add("guard"); return guardSays; }
            };
        }

        String chat() { try { return ModelServer.readPlan(ModelServer.dir()).getOrDefault("name", "?"); } catch (IOException e) { return "?"; } }
        long count(String... first) { return ran.stream().filter(c -> c.size() >= first.length && c.subList(0, first.length).equals(List.of(first))).count(); }
    }

    Machine machine;

    @BeforeEach void standIn() throws Exception {
        Path sys = Files.createTempDirectory(home, "sys");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        machine = new Machine();
        machine.install();
        ModelServer.SECOND_MS = 10;
        GuardFound.forget();
    }

    @AfterEach void restore() {
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        ModelServer.sums.clear(); ModelServer.sums.putAll(realSums); ModelServer.sizes.clear(); ModelServer.sizes.putAll(realSizes);
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.downloader = realDownloader; ModelServer.health = realHealth; ModelServer.asker = realAsker; ModelServer.loaded = realLoaded;
        ModelServer.SECOND_MS = 1000;
        System.setProperty("user.home", realHome);
        Config.invalidate();
        GuardFound.forget();
    }

    String install() {
        var out = new ByteArrayOutputStream();
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertFalse(r.startsWith("!"), r + "\n" + out);
        return out.toString(StandardCharsets.UTF_8);
    }

    String file(String name) throws IOException { return Files.readString(ModelServer.dir().resolve(name)); }

    /** The install's files, by name, with the scratch home written as /home/user so that the text can be compared with a fixed one. */
    Map<String, String> files() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String f : List.of("run.sh", "config.yaml", "run-embed.sh", "run-guard.sh", "plan.properties", "guard.properties", "previous"))
            if (Files.isRegularFile(ModelServer.dir().resolve(f))) out.put(f, file(f).replace(home.toString(), "/home/user"));
        out.put("unit", Files.readString(ModelServer.unitPath(ModelServer.Os.linux)).replace(home.toString(), "/home/user"));
        return out;
    }

    // ---- what must not change ----

    /**
     * What a 48 GB card got before the sizes were measured (written down from that code on 2026-12-03, before it changed): the 27B at
     * 131072 tokens for four requests at once, its picture file, the embeddings server, the guard. The files are to the letter; the plan
     * may carry new lines beside its old ones, which stay as they were. The guard's share of the card in the printed text is a measured
     * number that changed (2,133 MiB then, 2,290 MiB now), so the text is compared with that number taken out.
     */
    static final String RUN_48 = """
            #!/bin/sh
            # qwen3.8-27b in llama.cpp, started by llama-swap on demand; $1 is the port it assigned. The flags are the measured ones.
            # No way out: it runs on a Docker network that has no route to anything but this machine (researchzosho-model-shut, 172.16.211.0/28),
            # may not write raw packets, and answers this machine at 172.16.211.2:8080 ($1 is not used). When the network was removed it is made again here.
            docker network inspect researchzosho-model-shut >/dev/null 2>&1 || docker network create --internal --subnet 172.16.211.0/28 researchzosho-model-shut >/dev/null 2>&1
            exec docker run --rm --name researchzosho-model --gpus all --network researchzosho-model-shut --ip 172.16.211.2 --cap-drop NET_RAW -v /home/user/models:/m ghcr.io/ggml-org/llama.cpp:server-cuda \\
              -m /m/Qwen3.8-27B-UD-Q4_K_M.gguf --mmproj /m/mmproj-qwen3.8-27b-F16.gguf --host 0.0.0.0 --port 8080 --jinja -c 131072 --parallel 4 -ngl 99 --flash-attn on \\
              --chat-template-kwargs '{"reasoning_effort":"low"}'
            """;
    static final String CONFIG_48 = """
            # ResearchZosho: the model server on demand. llama-swap listens on 8211; the server starts on the first request
            # and stops after ttl seconds idle. `researchzosho model status` reads it.
            healthCheckTimeout: 600
            startPort: 10001
            logLevel: info
            models:
              "qwen3.8-27b":
                cmd: /home/user/.researchzosho/model/run.sh
                cmdStop: docker stop researchzosho-model
                proxy: http://172.16.211.2:8080
                ttl: 600
                aliases: ["local-model", "Qwen3.8-27B-UD-Q4_K_M.gguf", "/m/Qwen3.8-27B-UD-Q4_K_M.gguf"]
              "embed":
                cmd: /home/user/.researchzosho/model/run-embed.sh
                cmdStop: docker stop researchzosho-model-embed
                proxy: http://172.16.211.3:80
                checkEndpoint: /health
                ttl: 300
                aliases: ["Qwen/Qwen3-Embedding-0.6B", "text-embedding"]
              "guard":
                cmd: /home/user/.researchzosho/model/run-guard.sh
                cmdStop: docker stop researchzosho-model-guard
                proxy: http://172.16.211.4:8080
                checkEndpoint: /health
                ttl: 300
            groups:
              "embedding":
                swap: false
                exclusive: false
                persistent: true
                members: ["embed"]
              "screening":
                swap: false
                exclusive: false
                persistent: true
                members: ["guard"]
            """;
    static final String EMBED_48 = """
            #!/bin/sh
            # The embeddings server (Text Embeddings Inference, Qwen/Qwen3-Embedding-0.6B), started by llama-swap on demand beside the model; $1 is the port it assigned.
            # It reads its model from the folder it is given (under /home/user/.researchzosho/embed, which it sees as /data) and asks nobody for it.
            # No way out: it runs on a Docker network that has no route to anything but this machine (researchzosho-model-shut, 172.16.211.0/28),
            # may not write raw packets, and answers this machine at 172.16.211.3:80 ($1 is not used). When the network was removed it is made again here.
            docker network inspect researchzosho-model-shut >/dev/null 2>&1 || docker network create --internal --subnet 172.16.211.0/28 researchzosho-model-shut >/dev/null 2>&1
            exec docker run --rm --name researchzosho-model-embed --gpus all --network researchzosho-model-shut --ip 172.16.211.3 --cap-drop NET_RAW -v /home/user/.researchzosho/embed:/data:ro ghcr.io/huggingface/text-embeddings-inference:89-1.8 \\
              --model-id /data/Qwen3-Embedding-0.6B-97b0c61 --pooling last-token --max-client-batch-size 128 --max-batch-tokens 65536 --auto-truncate
            """;
    static final String GUARD_48 = """
            #!/bin/sh
            # The guard model (Qwen3Guard-Gen-0.6B in llama.cpp, on the same GPU as the model): it reads each page a research run fetches before the model is
            # asked about it. Started by llama-swap on demand beside the model; $1 is the port it assigned.
            # No way out: it runs on a Docker network that has no route to anything but this machine (researchzosho-model-shut, 172.16.211.0/28),
            # may not write raw packets, and answers this machine at 172.16.211.4:8080 ($1 is not used). When the network was removed it is made again here.
            docker network inspect researchzosho-model-shut >/dev/null 2>&1 || docker network create --internal --subnet 172.16.211.0/28 researchzosho-model-shut >/dev/null 2>&1
            exec docker run --rm --name researchzosho-model-guard --gpus all --network researchzosho-model-shut --ip 172.16.211.4 --cap-drop NET_RAW -v /home/user/models:/m ghcr.io/ggml-org/llama.cpp:server-cuda \\
              -m /m/Qwen3Guard-Gen-0.6B.Q8_0.gguf --host 0.0.0.0 --port 8080 --jinja -c 12288 --parallel 2 -ngl 99
            """;
    static final String PLAN_48 = """
            # ResearchZosho: what `model install` was told; a later release rewrites config.yaml from this
            name=qwen3.8-27b
            file=/home/user/models/Qwen3.8-27B-UD-Q4_K_M.gguf
            ctx=131072
            parallel=4
            extra=--chat-template-kwargs '{"reasoning_effort":"low"}'
            gpus=all
            idle_minutes=10
            share=false
            chosen=suggested
            network=shut
            subnet=172.16.211.0/28
            network_tried=TODAY
            """;
    static final String UNIT_48 = """
            [Unit]
            Description=ResearchZosho: the model server on demand (llama-swap)
            After=network-online.target docker.service

            [Service]
            ExecStart=/home/user/.researchzosho/model/llama-swap --config /home/user/.researchzosho/model/config.yaml --listen 127.0.0.1:8211
            Restart=always
            RestartSec=5

            [Install]
            WantedBy=default.target
            """;
    static final String SAID_48 = """
              Downloading the model Qwen3.8-27B-UD-Q4_K_M.gguf (about 16 GB) into /home/user/models. This is a large file and can take a while; it is checked when it is done.
              Downloading mmproj-qwen3.8-27b-F16.gguf (about 1 GB). With it the model can read pictures, such as scanned pages and photographs.
              Fetching llama-swap 255, the small program that starts the model when something needs it and stops it when nothing does.
              Downloading the guard model Qwen3Guard-Gen-0.6B.Q8_0.gguf (about 0.8 GB) into /home/user/models. It is checked when it is done.
              Downloading the embeddings model (Qwen/Qwen3-Embedding-0.6B, about 1.2 GB) into /home/user/.researchzosho/embed/Qwen3-Embedding-0.6B-97b0c61. It is checked when it is done.
              Asking the model for a first answer, to see that it works with no way out to the network. The model is loaded for this, which can take a few minutes with a large one.
              The model server has no way out to the network: its containers are on a Docker network with no route to anything but this machine. Tried just now: the model answered through it, and an outside address that another container reached could not be reached from inside.
              Done. The model starts by itself at http://127.0.0.1:8211 when the library needs it (it runs on CUDA in Docker), and stops again after 10 minutes with nothing to do, so it only uses the machine while it works. The library is set to use it.
              The embeddings server (Qwen/Qwen3-Embedding-0.6B) comes up at the same address beside it and stays; search by meaning is on. `researchzosho rebuild` indexes what is already on the shelves with it.
              A guard model now sits beside the model on the same card, at http://127.0.0.1:8211 (Qwen3Guard, about 0.8 GB to download and GUARD GB of the card). It reads each page a research run fetches first; when it says the page is safe, the model is not asked two of its three questions about the page, which saves time. The question about sexual content involving a child is always asked of the model. The library finds the guard by itself; researchzosho settings set page_guard_drive off turns it off.
              Tried just now: the guard model answered as it should, and the model answered with the guard loaded beside it.
            """;

    /** The plan with the lines of a later release taken out: the setting's record (setting=, placement=). */
    static String oldLines(String plan) { return plan.replaceAll("(?m)^(setting|placement)=.*\\n", ""); }

    void assertTodays48() throws IOException {
        Map<String, String> f = files();
        assertEquals(RUN_48, f.get("run.sh"));
        assertEquals(CONFIG_48, f.get("config.yaml"));
        assertEquals(EMBED_48, f.get("run-embed.sh"));
        assertEquals(GUARD_48, f.get("run-guard.sh"));
        assertEquals(UNIT_48, f.get("unit"));
        assertEquals(PLAN_48.replace("TODAY", LocalDate.now().toString()), oldLines(f.get("plan.properties")));
        assertEquals("proven", ModelServer.guardState(ModelServer.dir()).get("guard"));
    }

    @Test
    void pinA48GbCardGetsExactlyTodaysSetUp() throws Exception {
        String out = install().replace(home.toString(), "/home/user").replaceAll("and \\d\\.\\d GB of the card", "and GUARD GB of the card");
        assertEquals(SAID_48, out);
        assertTodays48();
        // with a desktop on the card, and with only 16 GB of RAM, the same
        for (int[] c : new int[][]{{49_140 - 410, 64}, {49_140, 16}}) {
            ModelServer.health = base -> false; assertFalse(ModelServer.uninstall(true).startsWith("!"));
            machine = new Machine(); machine.freeMiB = c[0]; machine.ramGb = c[1]; machine.install();
            install();
            assertTodays48();
        }
    }

    @Test
    void pinAnUpgradeDoesNotTouchAWorkingInstall() throws Exception {
        install();
        Map<String, String> before = files();
        var out = new ByteArrayOutputStream();
        machine.ran.clear();
        // the update at the service's start, and a typed `model upgrade`; then `model install` given again; on the card as it is, and when
        // it seems smaller (another program holds most of it now; it was another card)
        for (int[] card : new int[][]{{49_140, 49_140}, {49_140, 8_000}, {24_564, 24_564}}) {
            machine.cardMiB = card[0]; machine.freeMiB = card[1];
            assertEquals("", ModelServer.upgrade(new PrintStream(out, true)));
            assertEquals("", ModelServer.upgrade(new PrintStream(out, true), true, false));
            assertEquals(before, files(), "the files as they were");
            assertEquals("local-model", ModelServer.install(null, "all", 10, false, new PrintStream(out, true)), "nothing to change: the library uses the server as it is");
            assertEquals(before, files(), "the files as they were");
        }
        assertEquals(0, machine.count("systemctl", "--user", "restart"), "nothing restarted: " + machine.ran);
        assertFalse(out.toString().contains("set up again") || out.toString().contains("now gives"), out.toString());
    }

    // ---- the numbers in the program ----

    @Test
    void theRowsAndTheExpertsRowAgreeWithTheMeasuredSizes() {
        for (ModelServer.Row r : ModelServer.ROWS) {
            ModelServer.Sizes s = ModelServer.SIZES.get(r.name());
            assertNotNull(s, r.name() + " has measured sizes");
            ModelServer.Held top = s.settings().get(0), least = s.offered().get(s.offered().size() - 1);
            assertEquals(r.ctx(), top.ctx(), r.name() + ": the row's own setting is its largest measured");
            assertEquals(r.parallel(), top.parallel(), r.name());
            assertTrue(top.offered(), r.name());
            // minGb: the smallest card in whole GB that holds the smallest offered setting with nothing else on it (its picture reader in RAM where that was measured)
            assertEquals((int) Math.ceil(((least.withoutPicture() >= 0 ? least.withoutPicture() : least.withPicture()) + ModelServer.HEAD_MIB) / 1024.0), r.minGb(), r.name() + ": minGb from the sizes");
            for (int i = 1; i < s.settings().size(); i++) assertTrue(s.settings().get(i).withoutPicture() <= s.settings().get(i - 1).withoutPicture() || s.settings().get(i).withPicture() <= s.settings().get(i - 1).withPicture(), r.name() + ": largest first");
        }
        ModelServer.Row experts = ModelServer.ROWS.get(1);
        assertEquals(4_996, experts.moe().baseGb() * 1024, 1e-6, "the base at the row's own setting, as measured");
        assertEquals(459, experts.moe().gbPerLayer() * 1024, 1e-6, "a layer of experts, as measured");
        // the two numbers taken, not measured: the pinned 27B file's sizes, and the small rows' picture share
        assertEquals(25_170, ModelServer.SIZES.get("qwen3.8-27b").settings().get(0).withPicture());
        assertEquals(17_440, ModelServer.SIZES.get("qwen3.8-27b").settings().get(3).withoutPicture());
        for (String small : List.of("qwen3.5-9b", "gemma-4-e4b", "gemma-4-e2b")) assertTrue(ModelServer.SIZES.get(small).pictureTaken(), small);
        assertFalse(ModelServer.SIZES.get("qwen3.8-27b").pictureTaken());
        // the 27B for one request at a time is a measurement kept, not a setting it is offered at; every other measured setting is offered
        for (ModelServer.Row r : ModelServer.ROWS) for (ModelServer.Held h : ModelServer.SIZES.get(r.name()).settings())
            assertEquals(!(r.name().equals("qwen3.8-27b") && h.parallel() == 1), h.offered(), r.name() + " " + h.ctx() + "/" + h.parallel());
    }

    /**
     * The choice for each card, with 16 and 64 GB of RAM, with nothing else on the card and with 0.4 GB (410 MiB) of it held by a desktop;
     * the embeddings server is beside the model (a card Text Embeddings Inference has a version for). Worked by hand from the numbers of
     * 2026-12-03 (MiB): a model needs what it holds at the setting, + its picture file where that is on the card, + 1,331 for the embeddings
     * server (1.3 GB), + 1,024 head room, within what is free. The 27B with its picture file: 25,170 / 22,972 / 20,774 / 18,576 at 131072/4,
     * 98304/3, 65536/2, 32768/1 (the measured 25,782 / 23,584 / 21,386 / 19,188 less the 612 MiB the measured file was larger); gpt-oss-20b
     * 13,264; the 9B 6,378, Gemma 4 E4B 3,884, E2B 1,914, each + 1,136 for its picture file (taken). The 35B with its experts in RAM (32 GB
     * of RAM or more): base 4,996 / 4,294 / 3,558 at 65536/2, 32768/1, 32768/1 with -b 2048; then its picture file 1,108 and as many layers
     * of experts at 459 each as fit; none: every expert and the picture reader in RAM. The guard (2.3 GB, 2,355 MiB) goes beside a dense
     * model when what is left is that much; beside the 35B only with all 40 layers on the card.
     *   2 GB, 2,048: the smallest need is E2B's 1,914 + 1,331 + 1,024 = 4,269: nothing.
     *   4 GB, 4,096: the same 4,269 > 4,096: nothing (without an embeddings server it would be E2B: see the 4 GB card of 2026-12-03).
     *   6 GB, 6,144: beside the embeddings server only E2B fits (3,050 + 2,355 = 5,405), so the embeddings server gives way to a larger
     *     model: E4B (16 GB RAM). With 64 GB RAM and nothing on the card the 35B's smallest base fits beside it: 3,558 + 2,355 = 5,913 ≤
     *     6,144, no room for a layer: all in RAM; with the desktop (5,734) it does not, and the 35B for one request is set up without it.
     *   8 GB, 8,188: 9B 7,514 + 2,355 = 9,869 no, 6,378 + 2,355 = 8,733 no; E4B 5,020 + 2,355 = 7,375 yes. 64 GB RAM: the 35B at 65536/2,
     *     4,996 + 2,355 = 7,351, room 837 (427 with the desktop), less than its picture file: all in RAM.
     *  12 GB, 12,282: 9B 9,869, left 2,413 ≥ 2,355: the guard too (with the desktop 2,003: not). 64 GB: the 35B, room 4,931 − 1,108 = 3,823
     *     = 8 layers (with the desktop 4,521 − 1,108 = 3,413 = 7).
     *  16 GB, 16,380: gpt-oss 13,264 + 2,355 = 15,619 (left 761). 64 GB: the 35B, room 9,029 − 1,108 = 7,921 = 17 layers (desktop: 16).
     *  20 GB, 20,480: the 27B at 65536/2 needs 20,774 + 2,355 = 23,129: no; it is not offered for one request at a time (18,576 with its
     *     picture file, 17,440 without would fit): gpt-oss, left 4,861 (4,451 with the desktop): the guard too, as before. 64 GB: the 35B, room
     *     13,129 − 1,108 = 12,021 = 26 layers (desktop: 25), as before (26 then, from its own numbers).
     *  24 GB, 24,564: the 27B at 131072/4 needs 27,525, at 98304/3 25,327: no; at 65536/2 23,129: yes (24,154 with the desktop: yes);
     *     left 1,435: no guard.
     *  32 GB, 32,607: the 27B at 131072/4, 27,525, left 5,082: the guard. 48 GB, 49,140: the same, left 21,615.
     */
    @Test
    void theChoiceForEachCard() {
        record Card(int gb, int total) { }
        List<Card> cards = List.of(new Card(2, 2_048), new Card(4, 4_096), new Card(6, 6_144), new Card(8, 8_188), new Card(12, 12_282), new Card(16, 16_380), new Card(20, 20_480), new Card(24, 24_564), new Card(32, 32_607), new Card(48, 49_140));
        // card GB, RAM, desktop MiB -> row, ctx/parallel, placement, guard ("-" for nothing)
        Map<String, String> want = new LinkedHashMap<>();
        // the 4 GB card: nothing fits beside the embeddings server, so it gives way (as an install does): E2B with its picture file 3,050 +
        // 1,024 = 4,074 ≤ 4,096; with the desktop (3,686) its picture reader in RAM, 1,914 + 1,024 = 2,938. The 2 GB card: not even that
        for (int ram : new int[]{16, 64}) {
            want.put("2 " + ram + " 0", "-"); want.put("2 " + ram + " 410", "-");
            want.put("4 " + ram + " 0", "gemma-4-e2b 16384/1 [] no no-embed"); want.put("4 " + ram + " 410", "gemma-4-e2b 16384/1 [--no-mmproj-offload] no no-embed");
        }
        // 6 GB with less RAM: beside the embeddings server only E2B fits, and without it E4B does, so it gives way to E4B (the owner's
        // word, 2026-12-03): 5,020 + 1,024 = 6,044 with its picture file; with the desktop (5,734) its picture reader in RAM, 3,884 + 1,024
        want.put("6 16 0", "gemma-4-e4b 32768/1 [] no no-embed");        want.put("6 16 410", "gemma-4-e4b 32768/1 [--no-mmproj-offload] no no-embed");
        // 6 GB with 64 GB of RAM and the desktop: beside it only E2B again; without it the 35B for one request, 4,294 + 1,024 = 5,318 ≤ 5,734
        want.put("6 64 0", "qwen3.6-35b-a3b 32768/1 [--cpu-moe --no-mmproj-offload] no");   want.put("6 64 410", "qwen3.6-35b-a3b 32768/1 [--cpu-moe --no-mmproj-offload] no no-embed");
        want.put("8 16 0", "gemma-4-e4b 32768/1 [] no");                 want.put("8 16 410", "gemma-4-e4b 32768/1 [] no");
        want.put("8 64 0", "qwen3.6-35b-a3b 65536/2 [--cpu-moe --no-mmproj-offload] no");   want.put("8 64 410", "qwen3.6-35b-a3b 65536/2 [--cpu-moe --no-mmproj-offload] no");
        want.put("12 16 0", "qwen3.5-9b 32768/1 [] guard");              want.put("12 16 410", "qwen3.5-9b 32768/1 [] no");
        want.put("12 64 0", "qwen3.6-35b-a3b 65536/2 [--n-cpu-moe 32] no");   want.put("12 64 410", "qwen3.6-35b-a3b 65536/2 [--n-cpu-moe 33] no");
        want.put("16 16 0", "gpt-oss-20b 32768/1 [] no");                want.put("16 16 410", "gpt-oss-20b 32768/1 [] no");
        want.put("16 64 0", "qwen3.6-35b-a3b 65536/2 [--n-cpu-moe 23] no");   want.put("16 64 410", "qwen3.6-35b-a3b 65536/2 [--n-cpu-moe 24] no");
        want.put("20 16 0", "gpt-oss-20b 32768/1 [] guard");             want.put("20 16 410", "gpt-oss-20b 32768/1 [] guard");
        want.put("20 64 0", "qwen3.6-35b-a3b 65536/2 [--n-cpu-moe 14] no");   want.put("20 64 410", "qwen3.6-35b-a3b 65536/2 [--n-cpu-moe 15] no");
        for (int ram : new int[]{16, 64}) for (int desk : new int[]{0, 410}) {
            want.put("24 " + ram + " " + desk, "qwen3.8-27b 65536/2 [] no");
            want.put("32 " + ram + " " + desk, "qwen3.8-27b 131072/4 [] guard");
            want.put("48 " + ram + " " + desk, "qwen3.8-27b 131072/4 [] guard");
        }
        for (var e : want.entrySet()) if (!e.getValue().equals("-") && !e.getValue().endsWith("no-embed")) e.setValue(e.getValue() + " embed");
        Map<String, String> got = new LinkedHashMap<>();
        for (Card c : cards) for (int ram : new int[]{16, 64}) for (int desk : new int[]{0, 410}) {
            ModelServer.Fit f = ModelServer.suggestedFor(c.total() - desk, ram, true, null);   // the installer's own choice, the embeddings server giving way where an install lets it
            got.put(c.gb() + " " + ram + " " + desk, f == null ? "-" : f.row().name() + " " + f.row().ctx() + "/" + f.row().parallel() + " [" + f.placement() + "] " + (ModelServer.guardFits(f) ? "guard" : "no") + (f.embeds() ? " embed" : " no-embed"));
        }
        assertEquals(want, got);
        // the 4 GB card of 2026-12-03: 4,096 MiB, 3,632 free, 62 GB of RAM, a kind Text Embeddings Inference has no version for (no embeddings
        // server): the 35B's smallest base needs 3,558 + 1,024 = 4,582, no; E4B 3,884 + 1,024 = 4,908, no; E2B with its picture file
        // 3,050 + 1,024 = 4,074, no; E2B with its picture reader in RAM 1,914 + 1,024 = 2,938, yes. No room for the guard (694 left).
        ModelServer.Fit four = ModelServer.choose(3_632, 62, false, null);
        assertEquals("gemma-4-e2b 16384/1 [--no-mmproj-offload] no", four.row().name() + " " + four.row().ctx() + "/" + four.row().parallel() + " [" + four.placement() + "] " + (ModelServer.guardFits(four) ? "guard" : "no"));
        // a 24 GB card with no embeddings server beside the model holds one request more: 22,972 + 1,024 = 23,996
        assertEquals(98304, ModelServer.choose(24_564, 64, false, null).row().ctx());
        // the 35B's smaller batch, where it is chosen, is its own flags in place of the row's
        assertEquals("-b 2048 -ub 2048", ModelServer.choose(6_144, 64, true, null).row().extra());
    }

    // ---- the install at the chosen setting ----

    /** A 24 GB card with 64 GB of RAM, a kind with an embeddings server, a desktop holding 410 MiB. */
    void card24() { machine.cardMiB = 24_564; machine.freeMiB = 24_564 - 410; machine.ramGb = 64; }

    @Test
    void a24GbCardIsSetUpForTwoRequestsAtOnceAndSaysSo() throws Exception {
        card24();
        String out = install();
        assertTrue(out.startsWith("  The graphics card has 24 GB, 23.6 GB of it free, so the model qwen3.8-27b is set up for two requests at once instead of four.\n"), out);
        assertTrue(out.contains("There is no room on the card beside the model for the guard model (it needs about 2.3 GB), so it is not added."), out);
        String run = file("run.sh");
        assertTrue(run.contains("-m /m/Qwen3.8-27B-UD-Q4_K_M.gguf --mmproj /m/mmproj-qwen3.8-27b-F16.gguf --host 0.0.0.0 --port 8080 --jinja -c 65536 --parallel 2 -ngl 99 --flash-attn on \\\n  --chat-template-kwargs '{\"reasoning_effort\":\"low\"}'\n"), run);
        assertEquals(RUN_48.replace("-c 131072 --parallel 4", "-c 65536 --parallel 2"), run.replace(home.toString(), "/home/user"), "only the setting differs from the 48 GB card's");
        Map<String, String> plan = ModelServer.readPlan(ModelServer.dir());
        assertEquals("65536", plan.get("ctx")); assertEquals("2", plan.get("parallel")); assertEquals("card", plan.get("setting")); assertNull(plan.get("placement"));
        String status = ModelServer.status();
        assertTrue(status.contains("  model: qwen3.8-27b on CUDA in Docker, for two requests at once of up to 32,768 tokens each, stops after 10 idle minutes\n"), status);
        // the service's start leaves it as it is, and so does a card that seems larger later
        Map<String, String> before = files();
        machine.cardMiB = 49_140; machine.freeMiB = 49_140;
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false));
        assertEquals(before, files(), "an upgrade does not re-size a working install, up or down");
    }

    @Test
    void theFourGbCardOf20261203GetsTheSmallestModelWithItsPictureReaderInRam() throws Exception {
        machine.cardMiB = 4_096; machine.freeMiB = 3_632; machine.ramGb = 62; machine.computeCap = "6.1";
        String out = install();
        // its first line names the model it speaks of (on that card on 2026-12-03 it began "It reads pictures", with nothing named yet)
        assertTrue(out.startsWith("  The model gemma-4-e2b reads pictures (scanned pages, photographs) from RAM, which is slower, because the card has no room for its picture reader beside it.\n"), out);
        String run = file("run.sh");
        assertTrue(run.contains("-m /m/gemma-4-E2B-it-Q4_K_M.gguf --mmproj /m/mmproj-gemma-4-e2b-F16.gguf --host 0.0.0.0 --port 8080 --jinja -c 16384 --parallel 1 -ngl 99 --flash-attn on --no-mmproj-offload\n"), run);
        assertEquals("--no-mmproj-offload", ModelServer.readPlan(ModelServer.dir()).get("placement"));
        assertTrue(ModelServer.status().contains("  model: gemma-4-e2b on CUDA in Docker, for one request at a time of up to 16,384 tokens, pictures read from RAM, stops after 10 idle minutes\n"), ModelServer.status());
    }

    @Test
    void noModelFitsSaysSoWithTheCardsNumbersAndSetsUpNothing() throws Exception {
        machine.cardMiB = 2_048; machine.freeMiB = 2_048;
        var out = new ByteArrayOutputStream();
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(out, true));
        // not even with the embeddings server given way: E2B with its picture reader in RAM needs 1,914 + 1,024 = 2,938 MiB
        assertEquals("!no model this program has measured fits this machine: the graphics card has 2 GB, 2 GB of it free, and the smallest, gemma-4-e2b, needs 2.9 GB free, "
                + "a gigabyte of it kept spare. Nothing was set up. To use a model that runs on another machine instead: researchzosho model use <its address>", r);
        assertTrue(machine.fetched.isEmpty() && !Files.exists(ModelServer.dir()) && !Files.exists(ModelServer.unitPath(ModelServer.Os.linux)), "nothing fetched or written: " + machine.fetched);
        assertEquals(0, machine.count("systemctl"));
        assertNull(ModelServer.offer(), "setup offers nothing it cannot set up");
        // a model the person names that does not fit is said the same way, before anything is downloaded
        machine.cardMiB = 8_188; machine.freeMiB = 8_188;
        assertEquals("!the model gpt-oss-20b does not fit this machine: the graphics card has 8 GB, 8 GB of it free, and gpt-oss-20b needs 14 GB free, a gigabyte of it kept spare. "
                + "Nothing was set up. To use a model that runs on another machine instead: researchzosho model use <its address>", ModelServer.install(null, ModelServer.ROWS.get(2), "all", 10, false, new PrintStream(out, true)));
        assertTrue(machine.fetched.isEmpty());
    }

    @Test
    void anInstallGivenAgainWhileItsOwnModelIsLoadedChoosesTheSame() throws Exception {
        card24();
        install();
        Map<String, String> before = files();
        ModelServer.Fit first = ModelServer.suggested(null);
        // its own model loaded now: 20,774 MiB of the card are its process's; the proxy does not answer (it is being restarted), so
        // `model install` sets it up afresh
        machine.own.put(ModelServer.CONTAINER, new long[]{77_001, 20_774});
        machine.freeMiB = 24_564 - 410 - 20_774;
        ModelServer.Fit loaded = ModelServer.suggested(null);
        assertEquals(first.row(), loaded.row(), "the same model at the same setting");
        assertEquals(first.placement(), loaded.placement());
        machine.started = false;
        install();
        assertEquals(before, files(), "the same files");
        // the control: the same memory held by another program's process is not free: in 3.3 GB nothing fits beside the embeddings server, which
        // gives way, and the smallest model is set up with its picture reader in RAM
        machine.own.clear();
        ModelServer.Fit other = ModelServer.suggested(null);
        assertEquals("gemma-4-e2b", other.row().name()); assertFalse(other.embeds());
    }

    @Test
    void anUpgradeThatAddsTheEmbeddingsServerLaterKeepsTheChosenSetting() throws Exception {
        card24();
        ModelServer.Downloader works = ModelServer.downloader;
        ModelServer.downloader = (url, dest) -> { if (url.contains("Qwen3-Embedding")) throw new IOException("download failed: " + url); works.fetch(url, dest); };
        install();
        assertFalse(file("config.yaml").contains("\"embed\":"), "the control: no embeddings server yet");
        String run = file("run.sh");
        ModelServer.downloader = works;
        assertEquals("qwen3.8-27b", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false));
        assertTrue(file("config.yaml").contains("\"embed\":"), "added");
        Map<String, String> plan = ModelServer.readPlan(ModelServer.dir());
        assertEquals("65536", plan.get("ctx"), "the plan written again keeps the setting chosen for the card"); assertEquals("2", plan.get("parallel")); assertEquals("card", plan.get("setting"));
        assertEquals(run, file("run.sh"));
    }

    @Test
    void aModelFileThePersonNamesIsStartedAsBefore() throws Exception {
        Path own = home.resolve("mine.gguf"); Files.writeString(own, "x");
        card24();
        assertEquals("mine", ModelServer.install(own, "all", 10, false, new PrintStream(new ByteArrayOutputStream(), true)));
        Map<String, String> plan = ModelServer.readPlan(ModelServer.dir());
        assertEquals("131072", plan.get("ctx"), "its size is not known: the setting a card of this size was given before"); assertEquals("4", plan.get("parallel"));
        assertNull(plan.get("setting"));
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install();
        machine.cardMiB = 2_048; machine.freeMiB = 2_048;
        assertEquals("mine", ModelServer.install(own, "all", 10, false, new PrintStream(new ByteArrayOutputStream(), true)), "a 2 GB card, as before");
        assertEquals("16384", ModelServer.readPlan(ModelServer.dir()).get("ctx"));
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install();
        machine.cardMiB = 1_024; machine.freeMiB = 1_024;
        assertEquals("!about 1 GB for the model; the smallest measured model wants 2 GB", ModelServer.install(own, "all", 10, false, new PrintStream(new ByteArrayOutputStream(), true)));
    }

    // ---- the embeddings server gives way only when nothing fits beside it ----

    @Test
    void onAFourGbCardWithAnEmbeddingsServerTheEmbeddingsServerGivesWayAndNoUpgradeAddsItBack() throws Exception {
        machine.cardMiB = 4_096; machine.freeMiB = 4_096 - 410; machine.ramGb = 16;   // compute capability 8.9: Text Embeddings Inference has a version for it
        String out = install();
        assertTrue(out.contains("  The embeddings server (which lets the library search by meaning) is not installed, because the model was given the card's memory: the two do not fit on it together. "
                + "The library searches by words instead. If another machine runs one, point the setting RESEARCHZOSHO_EMBED at it.\n"), out);
        assertTrue(file("run.sh").contains("-m /m/gemma-4-E2B-it-Q4_K_M.gguf") && file("run.sh").contains("--no-mmproj-offload"), file("run.sh"));
        assertFalse(file("config.yaml").contains("\"embed\":") || Files.exists(ModelServer.dir().resolve("run-embed.sh")), file("config.yaml"));
        assertEquals("no-room", ModelServer.readPlan(ModelServer.dir()).get("embed"));
        assertNull(Config.stored("RESEARCHZOSHO_EMBED"));
        assertFalse(machine.fetched.stream().anyMatch(u -> u.contains("Qwen3-Embedding")), "its model not even fetched: " + machine.fetched);
        assertTrue(ModelServer.status().contains("  embeddings: none beside it: the model was given the card's memory: the two do not fit on it together (RESEARCHZOSHO_EMBED can point elsewhere)\n"), ModelServer.status());
        // the service's start and a typed upgrade do not add it: it would not fit
        Map<String, String> before = files();
        machine.ran.clear();
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false));
        assertEquals(before, files());
        assertEquals(0, machine.count("systemctl", "--user", "restart"));
    }

    @Test
    void theEmbeddingsServerGivesWayOnlyWhereNothingOrOnlyTheSmallestModelFitsBesideIt() throws Exception {
        // a 6 GB card, 16 GB of RAM: beside the embeddings server only Gemma 4 E2B fits (1,914 + 1,136 + 1,331 + 1,024 = 5,405 ≤ 6,144; E4B
        // would need 3,884 + 1,331 + 1,024 = 6,239 even with its picture reader in RAM); without it E4B fits with its picture file on the
        // card (3,884 + 1,136 + 1,024 = 6,044). The card goes to E4B and the embeddings server is not set up (the owner's word, 2026-12-03:
        // the smallest model's write-ups are headings with no text, and the library still searches by words)
        machine.cardMiB = 6_144; machine.freeMiB = 6_144; machine.ramGb = 16;
        ModelServer.Fit f = ModelServer.suggested(null);
        assertEquals("gemma-4-e4b", f.row().name()); assertFalse(f.embeds()); assertTrue(f.picturesOnCard());
        assertEquals("gemma-4-e2b", ModelServer.choose(6_144, 16, true, null).row().name(), "the control: beside it, only the smallest fits");
        // the same card with a desktop on it (5,734 free): E4B with its picture reader in RAM (3,884 + 1,024 = 4,908)
        machine.freeMiB = 5_734;
        f = ModelServer.suggested(null);
        assertEquals("gemma-4-e4b", f.row().name()); assertFalse(f.embeds()); assertFalse(f.picturesOnCard());
        // 4,710 MiB free: E4B does not fit even alone (4,908), so E2B stays beside the embeddings server, its picture reader in RAM
        // (1,914 + 1,331 + 1,024 = 4,269): the embeddings server gives way to a larger model, never for nothing
        machine.freeMiB = 4_710;
        f = ModelServer.suggested(null);
        assertEquals("gemma-4-e2b", f.row().name()); assertTrue(f.embeds());
        // an 8 GB card: E4B fits beside it (3,884 + 1,136 + 1,331 + 1,024 = 7,375 ≤ 8,188). The 9B would fit without it (6,378 + 1,024 =
        // 7,402), and the embeddings server stays: it gives way before the smallest model only, not between two larger ones
        machine.cardMiB = 8_188; machine.freeMiB = 8_188;
        f = ModelServer.suggested(null);
        assertEquals("gemma-4-e4b", f.row().name()); assertTrue(f.embeds());
        assertEquals("qwen3.5-9b", ModelServer.choose(8_188, 16, false, null).row().name(), "the control: without it, the 9B would fit");
        // a 24 GB card: the 27B beside it for two requests at once, though alone it would take three: never for a larger setting
        card24();
        assertEquals(2, ModelServer.suggested(null).row().parallel());
        assertTrue(ModelServer.suggested(null).embeds());
    }

    // ---- Windows reads the card's whole memory ----

    @Test
    void onWindowsAnInstallGivenAgainWithItsOwnModelLoadedChoosesTheSame() {
        ModelServer.os = ModelServer.Os.windows;
        machine.cardMiB = 24_564; machine.freeMiB = 24_564;
        ModelServer.Fit idle = ModelServer.suggested(null);
        assertEquals("qwen3.8-27b", idle.row().name()); assertEquals(2, idle.row().parallel());
        machine.freeMiB = 24_564 - 20_774;   // its own model loaded: nvidia-smi gives no process's memory under Windows' display driver, so the whole card is read
        ModelServer.Fit loaded = ModelServer.suggested(null);
        assertEquals(idle.row(), loaded.row());
        assertEquals(24_564, ModelServer.freeMiB(), 0.0, "the card's whole memory, as Windows was read before the sizes");
    }

    // ---- `researchzosho models` says what the installer does ----

    @Test
    void theModelsGuideSaysWhatTheInstallerSetsUpOnEachCard() {
        for (double gb : new double[]{2, 3, 4, 6, 8, 12, 16, 20, 24, 32, 48}) for (long ram : new long[]{16, 64}) {
            machine.ramGb = ram;
            ModelServer.Fit f = ModelServer.suggestedFor(gb * 1024, ram, true, null);
            String said = Models.describe(gb);
            if (f == null) { assertTrue(said.contains("Nothing measured runs in that."), gb + " GB: " + said); continue; }
            String first = said.substring(said.indexOf('\n') + 1);
            assertTrue(said.contains(Models.SEEN.get(f.row().name())[0] + ": ") && said.contains("`researchzosho model install` sets it up for " + ModelServer.requests(f.row().parallel())),
                    gb + " GB, " + ram + " GB RAM: the installer sets up " + f.row().name() + " for " + f.row().parallel() + "; models says: " + first);
            assertTrue(said.contains(" -c " + f.row().ctx() + " --parallel " + f.row().parallel() + " "), gb + " GB: the command at the installer's setting: " + said);
            // said of the installer's own choice, in that model's own lines (with RAM for the experts model the guide also shows the card's dense model)
            String its = said.lines().filter(l -> l.startsWith("  " + Models.SEEN.get(f.row().name())[0] + ": ")).findFirst().orElse("");
            assertEquals(!f.embeds(), its.contains("without the embeddings server"), gb + " GB, " + ram + " GB RAM: " + said);
        }
        // and every model's note says what each of its settings needs, from the same numbers
        for (int i = 0; i < ModelServer.ROWS.size(); i++) assertTrue(Models.TIERS.get(i).choices().get(0).note().endsWith(Models.needs(ModelServer.ROWS.get(i))));
    }

    // ---- an earlier release's install ----

    /**
     * An install as 0.8.x left it on a card too small for it: the row's one setting, the earlier way's files (the model gave no answer with
     * no way out, so the install stepped back), the plan lines that failure left, the service, the proxy answering, the model not.
     */
    void installOf08(ModelServer.Row row, String reason, String chosen) throws Exception {
        Path dir = ModelServer.dir(); Files.createDirectories(dir);
        Path models = home.resolve("models"), model = models.resolve(row.file());
        Files.createDirectories(models); Files.writeString(model, "x");
        if (ModelServer.VISION.containsKey(row.name())) Files.writeString(ModelServer.visionFile(row, model), "x");
        var p = ModelServer.plan(ModelServer.Os.linux, row, model, dir, ModelServer.unitPath(ModelServer.Os.linux), "all", 10, false, "89-1.8", "cuda", null, null, false,
                row.moe() == null ? "" : "--cpu-moe --no-mmproj-offload");
        ModelServer.recordGuard(dir, "no-room", "");   // the guard decided before: the upgrade's guard rule has nothing to do
        ModelServer.writeFiles(dir, ModelServer.filesOf(p));
        Files.createDirectories(p.unit().getParent()); Files.writeString(p.unit(), p.unitText());
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(row, model, "all", 10, false) + (chosen == null ? "" : "chosen=" + chosen + "\n")
                + "network=open\nnetwork_why=unproven\nnetwork_reason=" + reason + "\nnetwork_tried=2026-11-30\n");
        Files.writeString(dir.resolve("previous"), "\n\n\n");
        machine.started = true;
    }

    static final String SILENT = "the model did not answer through it (it returned HTTP 500: unspecific error: upstream command exited prematurely)";

    @Test
    void anUpgradeSetsUpAgainAnInstallWhoseModelNeverAnsweredBecauseItsSettingWasLargerThanTheCard() throws Exception {
        card24();
        installOf08(ModelServer.ROWS.get(0), SILENT, "suggested");
        String run = file("run.sh");
        var out = new ByteArrayOutputStream();
        assertEquals("qwen3.8-27b", ModelServer.upgrade(new PrintStream(out, true), true, false));
        assertTrue(out.toString().contains("  The model server of this machine was set up for more than its graphics card holds: qwen3.8-27b for four requests at once needs about 24.6 GB of the card, which has 24 GB in all, "
                + "so its model never answered. It is set up again for two requests at once, which the card holds; the model starts so the next time the library needs it.\n"), out.toString());
        assertEquals(run.replace(" -c 131072 --parallel 4 ", " -c 65536 --parallel 2 "), file("run.sh"), "only its setting changed");
        Map<String, String> plan = ModelServer.readPlan(ModelServer.dir());
        assertEquals("65536", plan.get("ctx")); assertEquals("2", plan.get("parallel")); assertEquals("card", plan.get("setting"));
        assertEquals("unproven", plan.get("network_why"), "the other lines as they were");
        assertEquals(1, machine.count("systemctl", "--user", "restart", ModelServer.UNIT));
        // done once: the next start changes nothing
        out.reset(); machine.ran.clear();
        assertEquals("", ModelServer.upgrade(new PrintStream(out, true), true, false));
        assertEquals(0, machine.count("systemctl", "--user", "restart"));
        // the same lines in another of the program's languages are read the same way
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install();
        installOf08(ModelServer.ROWS.get(0), Chrome.in("ja").t("the model did not answer through it ({0})", "HTTP 500"), "suggested");
        assertEquals("qwen3.8-27b", ModelServer.upgrade(new PrintStream(out, true), true, false));
    }

    @Test
    void anUpgradeLeavesEveryOtherInstallOfAnEarlierReleaseAsItIs() throws Exception {
        card24();
        record Case(String why, String reason, String chosen, int card) { }
        for (Case c : List.of(new Case("another cause than the model's silence", "an outside address answered from inside the container researchzosho-model", "suggested", 24_564),
                new Case("the person chose the model", SILENT, "yours", 24_564),
                new Case("the card holds the setting: the model may have answered the earlier way", SILENT, "suggested", 49_140))) {
            ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.ran.clear();
            machine.cardMiB = c.card(); machine.freeMiB = c.card();
            installOf08(ModelServer.ROWS.get(0), c.reason(), c.chosen());
            Map<String, String> before = files();
            assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false), c.why());
            assertEquals(before, files(), c.why());
            assertEquals(0, machine.count("systemctl", "--user", "restart"), c.why());
        }
        // proven with no way out: the model answered
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.ran.clear(); card24();
        installOf08(ModelServer.ROWS.get(0), SILENT, "suggested");
        Files.writeString(ModelServer.dir().resolve("plan.properties"), file("plan.properties").replaceAll("(?m)^network.*\\n", "") + "network=shut\nsubnet=172.16.211.0/28\nnetwork_tried=2026-11-30\n");
        Map<String, String> before = files();
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false));
        assertEquals(before, files(), "a model proven to answer");
    }

    @Test
    void anInstallWhoseModelFitsTheCardAtNoSettingIsSaidAtAnUpgradeAndChosenAfreshByModelInstall() throws Exception {
        machine.cardMiB = 4_096; machine.freeMiB = 3_632; machine.ramGb = 62; machine.computeCap = "6.1";
        installOf08(ModelServer.ROWS.get(1), SILENT, "suggested");   // the 35B, every expert in RAM, as 0.8.5 set it up there
        Map<String, String> before = files();
        var out = new ByteArrayOutputStream();
        assertEquals("", ModelServer.upgrade(new PrintStream(out, true), true, false));
        assertTrue(out.toString().contains("  The model server of this machine was set up for more than its graphics card holds: qwen3.6-35b-a3b for two requests at once needs about 4.9 GB of the card, which has 4 GB in all, "
                + "so its model never answered. It fits this card at no setting; researchzosho model install sets up gemma-4-e2b instead, which fits (a download of about 3 GB).\n"), out.toString());
        assertEquals(before, files(), "an upgrade downloads no other model by itself");
        // `model install` given again: taken out, and the model this card holds set up
        out.reset();
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(out, true));
        assertEquals("gemma-4-e2b", r, out.toString());
        assertTrue(out.toString().startsWith("  The model server of this machine was set up for more than its graphics card holds: qwen3.6-35b-a3b") && out.toString().contains("It fits this card at no setting, so it is taken out, and the model this card holds is set up instead."), out.toString());
        assertTrue(file("run.sh").contains("-c 16384 --parallel 1 -ngl 99 --flash-attn on --no-mmproj-offload"), file("run.sh"));
    }

    @Test
    void theSlotOfAnEarlierReleaseIsNeverPutBackOverASettingChosenForTheCard() throws Exception {
        // a 9B install on the slot an earlier release wrote (16384 for one): moved to its row's 32768 at an upgrade, as before
        ModelServer.Row nine = ModelServer.ROWS.get(3), old = new ModelServer.Row(nine.name(), nine.minGb(), nine.hf(), nine.revision(), nine.file(), nine.sha256(), nine.bytes(), 16384, 1, nine.extra(), null);
        installOf08(old, "x", "suggested");
        Files.writeString(ModelServer.dir().resolve("plan.properties"), file("plan.properties").replaceAll("(?m)^network.*\\n", "") + "network=shut\nsubnet=172.16.211.0/28\nnetwork_tried=2026-11-30\n");
        ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false);
        assertTrue(file("run.sh").contains(" -c 32768 --parallel 1 "), "the control: an old default is moved: " + file("run.sh"));
        // the same slot written by an install that chose it for its card is left as it is
        Files.writeString(ModelServer.dir().resolve("run.sh"), file("run.sh").replace(" -c 32768 --parallel 1 ", " -c 16384 --parallel 1 "));
        Files.writeString(ModelServer.dir().resolve("plan.properties"), file("plan.properties").replace("ctx=32768", "ctx=16384") + "setting=card\n");
        ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true), true, false);
        assertTrue(file("run.sh").contains(" -c 16384 --parallel 1 ") && "16384".equals(ModelServer.readPlan(ModelServer.dir()).get("ctx")), "a setting chosen for the card is not moved up: " + file("run.sh"));
    }
}
