package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The model server with no way out (0.8.1). On Linux `model install` puts the model's and the embeddings' containers on a Docker
 * network that has no route to anything but the machine, proves it (the servers answer through it, an outside address does not
 * answer from inside), and steps back to the earlier way when the proof does not hold. A stand-in answers for docker, for the
 * machine's routes and for the model, so every branch runs here: the arrangement written, each step back, what the status says, an
 * earlier version's install left alone and changed over when asked.
 */
class ModelServerShutInTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final Map<String, Long> realSizes = new HashMap<>(ModelServer.sizes);
    final String realHome = System.getProperty("user.home");
    Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    static final String SHA_X = "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";   // sha256 of "x", what the stand-in's downloads hold
    static final String NET = ModelServer.NETWORK, RANGE = "172.16.211.0/28";
    static final String HOME_ROUTES = "default via 192.168.1.1 dev eth0 proto dhcp src 192.168.1.20 metric 100\n192.168.1.0/24 dev eth0 proto kernel scope link src 192.168.1.20\n"
            + "172.17.0.0/16 dev docker0 proto kernel scope link src 172.17.0.1 linkdown\nlocal 127.0.0.0/8 dev lo table local proto kernel scope host src 127.0.0.1\n";

    @TempDir Path home;

    /** The machine the stand-in describes: its routes, Docker's networks, what the proof's commands answer, what the model answers. */
    final class Machine {
        final List<List<String>> ran = new ArrayList<>();
        final Map<String, String> networks = new LinkedHashMap<>();   // name → "true|false subnet"
        final List<String> fetched = new ArrayList<>(), asked = new ArrayList<>();
        String routes = HOME_ROUTES;
        List<String> refused = List.of();              // ranges Docker will not give
        int control = 0, inside = 7, insideEmbed = 7, names = 2, ip = 0, pull = 0;
        boolean images = true, proxyUpWhenShut = true, started, bridgesRouted = true;
        String controlSaid = "13.33.109.46";
        String modelShut = "", modelOpen = "", embedShut = "", embedOpen = "";   // "": answers; "!why": does not
        String startSays = "", computeCap = "8.9", linger = "no";                // the model's program started once by its script; the card's kind; login linger
        int startCode = 1, freeMiB = 16380, freeWhenAsked = -1;                 // freeWhenAsked: what is free once the model is asked (a desktop took the rest)

        boolean shutNow() { try { return Files.readString(ModelServer.dir().resolve("config.yaml")).contains("proxy: http://172.") || Files.readString(ModelServer.dir().resolve("config.yaml")).contains("proxy: http://10."); } catch (IOException e) { return false; } }

        /** The link systemctl makes in the folder of what default.target wants when it enables a unit, and takes away when it disables it. */
        Path wanted() { return ModelServer.unitPath(ModelServer.Os.linux).resolveSibling("default.target.wants").resolve(ModelServer.UNIT + ".service"); }

        ModelServer.Result run(List<String> cmd) {
            ran.add(cmd);
            String c = cmd.get(0), all = String.join(" ", cmd);
            if (c.endsWith("run.sh")) return new ModelServer.Result(startCode, startSays);
            if (c.equals("loginctl")) {
                if (cmd.get(1).equals("show-user")) return new ModelServer.Result(0, linger + "\n");
                if (cmd.get(1).equals("enable-linger")) linger = "yes";
                if (cmd.get(1).equals("disable-linger")) linger = "no";
                return new ModelServer.Result(0, "");
            }
            if (c.equals("nvidia-smi") && all.contains("memory.free")) return new ModelServer.Result(0, freeMiB + "\n");
            if (c.equals("nvidia-smi") && all.contains("compute_cap")) return computeCap == null ? new ModelServer.Result(2, "Field \"compute_cap\" is not a valid field to query.\n") : new ModelServer.Result(0, computeCap + "\n");
            if (c.equals("systemctl") && cmd.contains("enable")) {
                try { Files.createDirectories(wanted().getParent()); Files.writeString(wanted(), "link"); } catch (IOException e) { return new ModelServer.Result(1, e.toString()); }
            }
            if (c.equals("systemctl") && cmd.contains("disable")) {
                started = false;
                try { Files.deleteIfExists(wanted()); } catch (IOException e) { return new ModelServer.Result(1, e.toString()); }
                return new ModelServer.Result(0, "");
            }
            if (c.equals("ip")) {   // the machine's routes, and one for each Docker network: its bridge is an interface of the machine (not so with rootless Docker)
                StringBuilder b = new StringBuilder(routes);
                if (bridgesRouted) networks.forEach((name, net) -> { String subnet = net.split(" ")[1]; if (!routes.contains(subnet + " dev br-")) b.append(subnet).append(" dev br-6bd65cf20e25 proto kernel scope link src ").append(subnet.replaceFirst("\\.\\d+/\\d+$", ".1")).append(" linkdown\n"); });
                return new ModelServer.Result(ip, b.toString());
            }
            if (c.equals("nvidia-smi")) return new ModelServer.Result(0, all.contains("compute_cap") ? "8.9\n" : all.contains("name,") ? "NVIDIA RTX A4000, 16380\n" : "16380\n");
            if (c.startsWith("curl")) return new ModelServer.Result(0, "HTTP/2 200\ncontent-length: 13780000000\n");
            if (c.equals("tar")) {
                try { Path into = Path.of(cmd.get(cmd.indexOf("-C") + 1)); Files.createDirectories(into); Files.writeString(into.resolve("llama-swap"), "x"); } catch (IOException e) { return new ModelServer.Result(1, e.toString()); }
                return new ModelServer.Result(0, "");
            }
            if (c.equals("systemctl")) { if (cmd.contains("enable") || cmd.contains("restart")) started = true; return new ModelServer.Result(0, cmd.contains("is-active") ? "active\n" : ""); }
            if (!c.equals("docker")) return new ModelServer.Result(0, "");
            String verb = cmd.get(1);
            if (verb.equals("info")) return new ModelServer.Result(0, "map[nvidia:{...} runc:{...}]");
            if (verb.equals("network")) {
                String op = cmd.get(2);
                if (op.equals("inspect")) {
                    String have = networks.get(cmd.get(3));
                    if (have == null) return new ModelServer.Result(1, "Error response from daemon: network " + cmd.get(3) + " not found\n");
                    return new ModelServer.Result(0, (all.contains(".IPAM") ? have : have.split(" ")[0]) + "\n");
                }
                if (op.equals("create")) {
                    String subnet = cmd.get(cmd.indexOf("--subnet") + 1), name = cmd.get(cmd.size() - 1);
                    if (refused.contains(subnet)) return new ModelServer.Result(1, "Error response from daemon: invalid pool request: Pool overlaps with other one on this address space\n");
                    networks.put(name, cmd.contains("--internal") + " " + subnet);
                    return new ModelServer.Result(0, "6bd65cf20e25\n");
                }
                if (op.equals("rm")) return new ModelServer.Result(networks.remove(cmd.get(3)) != null ? 0 : 1, "");
            }
            if (verb.equals("image")) return new ModelServer.Result(images ? 0 : 1, images ? "sha256:abc\n" : "Error response from daemon: No such image\n");
            if (verb.equals("pull")) return new ModelServer.Result(pull, pull == 0 ? "" : "Error response from daemon: Get \"https://ghcr.io/v2/\": dial tcp: lookup ghcr.io: no such host\n");
            if (verb.equals("run") && cmd.contains("--entrypoint")) return new ModelServer.Result(control, control == 0 ? controlSaid : "curl: (6) Could not resolve host: huggingface.co\n");
            if (verb.equals("exec") && cmd.contains("curl")) {
                int rc = cmd.get(2).equals(ModelServer.EMBED_CONTAINER) ? insideEmbed : inside;
                return new ModelServer.Result(rc, rc == 7 ? "curl: (7) Failed to connect to 13.33.109.46 port 443 after 0 ms: Couldn't connect to server\n" : rc >= 125 ? "OCI runtime exec failed: exec failed: unable to start container process: exec: \"curl\": executable file not found in $PATH\n" : "");
            }
            if (verb.equals("exec") && cmd.contains("getent")) return new ModelServer.Result(names, names == 0 ? "2600:9000:200b:c000:17:b174:6d00:93a1 huggingface.co\n" : "");
            return new ModelServer.Result(0, "");
        }

        void install() {
            ModelServer.os = ModelServer.Os.linux;
            ModelServer.runner = this::run;
            ModelServer.downloader = (url, dest) -> {
                fetched.add(url); Files.createDirectories(dest.getParent()); Files.writeString(dest, "x");
                ModelServerTest.standsFor(dest);
            };
            ModelServer.health = base -> started && (proxyUpWhenShut || !shutNow());
            ModelServer.asker = new ModelServer.Asker() {
                @Override public String complete(String base, String model, int seconds) { asked.add("complete " + (shutNow() ? "shut" : "open")); if (freeWhenAsked >= 0) freeMiB = freeWhenAsked; return shutNow() ? modelShut : modelOpen; }
                @Override public String embed(String base, int seconds) { asked.add("embed " + (shutNow() ? "shut" : "open")); return shutNow() ? embedShut : embedOpen; }
                @Override public void rest(String base) { asked.add("rest"); }
            };
        }

        boolean ranLine(String... words) { return ran.stream().anyMatch(c -> c.equals(List.of(words))); }
        long count(String... first) { return ran.stream().filter(c -> c.size() >= first.length && c.subList(0, first.length).equals(List.of(first))).count(); }
    }

    Machine machine;

    @BeforeEach void standIn() throws Exception {
        Path sys = Files.createTempDirectory("rz-sys");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        machine = new Machine();
        machine.install();
        ModelServer.SECOND_MS = 10;   // the stand-in proxy answers or not by the machine's state, never by the time: a wait for it need not last its seconds
    }

    @AfterEach void restore() {
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        ModelServer.sums.clear(); ModelServer.sums.putAll(realSums); ModelServer.sizes.clear(); ModelServer.sizes.putAll(realSizes);
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.downloader = realDownloader; ModelServer.health = realHealth; ModelServer.asker = realAsker; ModelServer.SECOND_MS = 1000;
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    @Test
    void anUninstallTriesAgainWhatAProgramJustStoppedStillHolds() throws Exception {
        // Windows, 2026-12-03: `model uninstall` given right after the model had answered could not delete llama.cpp's DLLs (the program,
        // stopped a moment before, still held them), failed on the folder that was not empty, said only that folder's path and ended with 1
        assertFalse(install().startsWith("!"));
        Path dir = ModelServer.dir(), dll = dir.resolve("llama").resolve("ggml.dll");
        Files.createDirectories(dll.getParent()); Files.writeString(dll, "x");
        AtomicInteger tries = new AtomicInteger();
        try {
            ModelServer.deleter = p -> {
                if (p.equals(dll) && tries.getAndIncrement() < 2) throw new FileSystemException(p.toString(), null, "The process cannot access the file because it is being used by another process");
                Files.deleteIfExists(p);
            };
            String said = ModelServer.uninstall(true);
            assertFalse(said.startsWith("!") || said.contains("could not be removed"), said);
            assertTrue(said.startsWith("removed the service and the proxy; the model files in "), said);
            assertEquals(3, tries.get(), "held twice, let go the third time");
            assertFalse(Files.exists(dir), "the folder is gone");
        } finally { ModelServer.deleter = Files::deleteIfExists; }
    }

    @Test
    void anUninstallSaysWhatIsStillHeldAndTheNextOneRemovesIt() throws Exception {
        assertFalse(install().startsWith("!"));
        Path dir = ModelServer.dir(), dll = dir.resolve("llama").resolve("ggml.dll");
        Files.createDirectories(dll.getParent()); Files.writeString(dll, "x");
        try {
            ModelServer.deleter = p -> {
                if (p.equals(dll)) throw new FileSystemException(p.toString(), null, "The process cannot access the file because it is being used by another process");
                Files.deleteIfExists(p);
            };
            String said = ModelServer.uninstall(true);
            assertFalse(said.startsWith("!"), "the model server is uninstalled; a file left is said, it is no failure: " + said);
            assertTrue(said.endsWith("; 1 file of it in " + dir + " could not be removed yet, because a program that was just stopped still holds it: give this command again in a moment. " + ModelServer.LINGER_OFF), said);
            assertTrue(Files.exists(dll) && !Files.exists(dir.resolve("config.yaml")), "all but the held file is gone");
        } finally { ModelServer.deleter = Files::deleteIfExists; }
        String again = ModelServer.uninstall(true);
        assertTrue(again.startsWith("no model server of this program's is set up here; what an install or an uninstall before this one left in " + dir + " is removed"), again);
        assertFalse(Files.exists(dir));
    }

    String install() {
        var out = new ByteArrayOutputStream();
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(out, true));
        assertFalse(r.startsWith("!"), r + "\n" + out);
        return out.toString();
    }

    String file(String name) throws IOException { return Files.readString(ModelServer.dir().resolve(name)); }
    Map<String, String> plan() throws IOException { return ModelServer.readPlan(ModelServer.dir()); }

    /** The three files as the earlier way writes them for this machine's install: what a step back has to leave, to the letter. */
    Map<String, String> earlierFiles(String folder) {
        Path models = home.resolve("models");
        return ModelServer.filesOf(ModelServer.plan(ModelServer.Os.linux, ModelServer.rowFor(16, 16), models.resolve("gpt-oss-20b-F16.gguf"), ModelServer.dir(), ModelServer.unitPath(ModelServer.Os.linux), "all", 10, false, "89-1.8", "cuda", null, folder));
    }

    void assertEarlierWay(String folder) throws IOException {
        for (var f : earlierFiles(folder).entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey() + " is the earlier way's, to the letter");
        assertTrue(file("run.sh").contains(" -p 127.0.0.1:$1:8080 ") && !file("run.sh").contains("--network"), file("run.sh"));
        assertNull(machine.networks.get(NET), "the network of the attempt is gone");
    }

    // ---- the arrangement written ----

    @Test
    void theEarlierWaysFilesAreToTheLetterWhatVersion080Wrote(@TempDir Path tmp) {
        Path dir = tmp.resolve("model"), models = tmp.resolve("models");
        var row = new ModelServer.Row("qwen3.5-4b-bf16", 0, "", "Qwen3.5-4B-bf16.gguf", "", 65536, 2, "");
        var p = ModelServer.plan(ModelServer.Os.linux, row, models.resolve("Qwen3.5-4B-bf16.gguf"), dir, tmp.resolve("u.service"), "all", 10, false, "89-1.8", "cuda", null, null);
        // the files released 0.8.0 wrote for this install, as kept from its own code on 2026-11-20; only the folders differ
        assertEquals("#!/bin/sh\n"
                + "# qwen3.5-4b-bf16 in llama.cpp, started by llama-swap on demand; $1 is the port it assigned. The flags are the measured ones.\n"
                + "exec docker run --rm --name researchzosho-model --gpus all -p 127.0.0.1:$1:8080 -v " + models + ":/m ghcr.io/ggml-org/llama.cpp:server-cuda \\\n"
                + "  -m /m/Qwen3.5-4B-bf16.gguf --host 0.0.0.0 --port 8080 --jinja -c 65536 --parallel 2 -ngl 99 --flash-attn on\n", p.runScript());
        assertEquals("#!/bin/sh\n"
                + "# The embeddings server (Text Embeddings Inference, Qwen/Qwen3-Embedding-0.6B), started by llama-swap on demand beside the model; $1 is the port it assigned.\n"
                + "# The model downloads into " + Embed.dir() + " on the first start.\n"
                + "exec docker run --rm --name researchzosho-model-embed --gpus all -p 127.0.0.1:$1:80 -v " + Embed.dir().toAbsolutePath() + ":/data ghcr.io/huggingface/text-embeddings-inference:89-1.8 \\\n"
                + "  --model-id Qwen/Qwen3-Embedding-0.6B --pooling last-token --max-client-batch-size 128 --max-batch-tokens 65536 --auto-truncate\n", p.embedScript());
        assertEquals("# ResearchZosho: the model server on demand. llama-swap listens on 8211; the server starts on the first request\n"
                + "# and stops after ttl seconds idle. `researchzosho model status` reads it.\n"
                + "healthCheckTimeout: 600\nstartPort: 10001\nlogLevel: info\nmodels:\n"
                + "  \"qwen3.5-4b-bf16\":\n    cmd: " + dir.resolve("run.sh") + " ${PORT}\n    cmdStop: docker stop researchzosho-model\n    proxy: http://127.0.0.1:${PORT}\n    ttl: 600\n"
                + "    aliases: [\"local-model\", \"Qwen3.5-4B-bf16.gguf\", \"/m/Qwen3.5-4B-bf16.gguf\"]\n"
                + "  \"embed\":\n    cmd: " + dir.resolve("run-embed.sh") + " ${PORT}\n    cmdStop: docker stop researchzosho-model-embed\n    proxy: http://127.0.0.1:${PORT}\n    checkEndpoint: /health\n    ttl: 300\n"
                + "    aliases: [\"Qwen/Qwen3-Embedding-0.6B\", \"text-embedding\"]\n"
                + "groups:\n  \"embedding\":\n    swap: false\n    exclusive: false\n    persistent: true\n    members: [\"embed\"]\n", p.configYaml());
    }

    @Test
    void withNoWayOutEachContainerIsOnTheNetworkAtItsAddressAndTheProxyPassesToIt(@TempDir Path tmp) {
        Path dir = tmp.resolve("model"), models = tmp.resolve("models");
        var shut = ModelServer.Shut.of(RANGE);
        assertEquals("172.16.211.2", shut.modelAt()); assertEquals("172.16.211.3", shut.embedAt());
        var row = ModelServer.rowFor(16, 16);
        var open = ModelServer.plan(ModelServer.Os.linux, row, models.resolve(row.file()), dir, tmp.resolve("u"), "3", 10, false, "89-1.8", "cuda", null, "/data/" + Embed.FOLDER);
        var p = ModelServer.plan(ModelServer.Os.linux, row, models.resolve(row.file()), dir, tmp.resolve("u"), "3", 10, false, "89-1.8", "cuda", shut, "/data/" + Embed.FOLDER);
        String run = p.runScript(), embed = p.embedScript(), y = p.configYaml();
        assertTrue(run.contains("exec docker run --rm --name researchzosho-model --gpus '\"device=3\"' --network " + NET + " --ip 172.16.211.2 --cap-drop NET_RAW -v " + models + ":/m ghcr.io/ggml-org/llama.cpp:server-cuda"), run);
        assertFalse(run.contains(" -p ") || embed.contains(" -p "), "no port of the machine is published: " + run + embed);
        assertTrue(run.contains("\ndocker network inspect " + NET + " >/dev/null 2>&1 || docker network create --internal --subnet " + RANGE + " " + NET + " >/dev/null 2>&1\nexec docker run "), "a network that was removed is made again before the start: " + run);
        assertTrue(embed.contains("--name researchzosho-model-embed --gpus '\"device=3\"' --network " + NET + " --ip 172.16.211.3 --cap-drop NET_RAW -v " + Embed.dir().toAbsolutePath() + ":/data:ro " + Embed.IMAGE + ":89-1.8"), embed);
        assertTrue(embed.contains("--model-id /data/" + Embed.FOLDER + " --pooling last-token") && !embed.contains("--model-id " + Embed.MODEL), "it reads its model from the folder and asks nobody: " + embed);
        assertTrue(y.contains("    cmd: " + dir.resolve("run.sh") + "\n    cmdStop: docker stop researchzosho-model\n    proxy: http://172.16.211.2:8080\n"), y);
        assertTrue(y.contains("    cmd: " + dir.resolve("run-embed.sh") + "\n    cmdStop: docker stop researchzosho-model-embed\n    proxy: http://172.16.211.3:80\n"), y);
        assertFalse(y.contains("${PORT}"), "the proxy assigns no port: " + y);
        assertEquals(open.unitText(), p.unitText(), "the service is the same one");
        // one text decides the difference, both ways: turned back, the files are the earlier way's to the letter
        assertEquals(ModelServer.filesOf(open), ModelServer.toOpen(dir, ModelServer.filesOf(p)));
        assertEquals(ModelServer.filesOf(p), ModelServer.toShut(dir, ModelServer.filesOf(open), shut));
        // llama.cpp as the embeddings server (an AMD or Intel chip) listens on 8080 inside, and its container is turned the same way
        var amd = ModelServer.plan(ModelServer.Os.linux, row, models.resolve(row.file()), dir, tmp.resolve("u"), "all", 10, false, "llama", "vulkan", shut, null);
        assertTrue(amd.embedScript().contains("--device /dev/dri --group-add video --network " + NET + " --ip 172.16.211.3 --cap-drop NET_RAW -v " + models + ":/m ghcr.io/ggml-org/llama.cpp:server-vulkan") && amd.configYaml().contains("proxy: http://172.16.211.3:8080\n"), amd.embedScript() + amd.configYaml());
        assertTrue(amd.runScript().contains("--device /dev/dri --group-add video --network " + NET + " --ip 172.16.211.2 --cap-drop NET_RAW"), amd.runScript());
        // where the server is a plain program there is no container to shut in: the plan is what it was
        var mac = ModelServer.plan(ModelServer.Os.macos, ModelServer.rowFor(11, 16), models.resolve("Qwen3.5-9B-Q4_K_M.gguf"), dir, tmp.resolve("p"), "all", 10, false, "llama", "", shut, null);
        assertEquals(ModelServer.plan(ModelServer.Os.macos, ModelServer.rowFor(11, 16), models.resolve("Qwen3.5-9B-Q4_K_M.gguf"), dir, tmp.resolve("p"), "all", 10, false, "llama").configYaml(), mac.configYaml());
        // files that are not of the shape this program writes are not turned at all
        Map<String, String> edited = new LinkedHashMap<>(ModelServer.filesOf(open));
        edited.put("run.sh", edited.get("run.sh").replace("-p 127.0.0.1:$1:8080", "-p 8080:8080"));
        assertNull(ModelServer.toShut(dir, edited, shut), "a start script with another published port is the person's own");
    }

    // ---- the free range ----

    @Test
    void theNetworkTakesTheFirstRangeNoRouteOfTheMachineOverlapsAndDockerAccepts() {
        assertArrayEquals(new long[]{0xAC10D300L, 0xAC10D30FL}, ModelServer.range("172.16.211.0/28"));
        assertNull(ModelServer.range("172.16.211.0/40")); assertNull(ModelServer.range("default")); assertNull(ModelServer.range("300.1.1.1"));
        var used = ModelServer.routed(HOME_ROUTES + "100.64.0.5 dev tailscale0 table 52\n0.0.0.0/0 via 10.9.0.1 dev wg0 table 51820\n");
        assertEquals(10, used.size(), "every range and address the routes name (the destinations, the gateways, the machine's own addresses), and not 0.0.0.0/0, which is the default written another way");
        assertTrue(used.stream().noneMatch(r -> r[0] == 0 && r[1] > 0xFFFFFFF0L), "the default route names no range");
        // a home machine: the first of the list is free
        var made = ModelServer.makeNetwork();
        assertEquals(RANGE, made.shut().subnet()); assertNull(made.why());
        assertEquals("true " + RANGE, machine.networks.get(NET), "made with --internal and that range");
        assertTrue(machine.ranLine("docker", "network", "create", "--internal", "--subnet", RANGE, NET), machine.ran.toString());
        // one this program made is used as it is, whatever the routes say now (its own route is among them)
        machine.ran.clear(); machine.routes = HOME_ROUTES + "172.16.211.0/28 dev br-6bd65cf20e25 proto kernel scope link src 172.16.211.1 linkdown\n";
        assertEquals(RANGE, ModelServer.makeNetwork().shut().subnet());
        assertEquals(0, machine.count("docker", "network", "create"), "nothing is made twice");
        // a tunnel routes all of 172.16: the next range that nothing overlaps
        machine.networks.clear(); machine.routes = HOME_ROUTES + "172.16.0.0/12 via 10.8.0.1 dev tun0\n10.8.0.0/24 dev tun0 proto kernel scope link src 10.8.0.6\n";
        assertEquals("10.213.71.0/28", ModelServer.makeNetwork().shut().subnet());
        // a virtual machine's network holds one address of a range: that range is not taken either
        machine.networks.clear(); machine.routes = HOME_ROUTES + "172.16.211.8 dev vmnet1 scope link\n";
        assertEquals("10.213.71.0/28", ModelServer.makeNetwork().shut().subnet());
        // Docker refuses a range one of its own networks holds: the next
        machine.networks.clear(); machine.routes = HOME_ROUTES; machine.refused = List.of(RANGE, "10.213.71.0/28");
        assertEquals("172.16.93.0/28", ModelServer.makeNetwork().shut().subnet());
        // nothing free, or Docker refuses every one: nothing is made, and the reason is words
        machine.networks.clear(); machine.refused = ModelServer.RANGES;
        made = ModelServer.makeNetwork();
        assertNull(made.shut()); assertTrue(made.why().startsWith("Docker did not make its network (Error response from daemon: invalid pool request"), made.why());
        machine.refused = List.of(); machine.routes = "10.0.0.0/8 dev tun0\n172.16.0.0/12 dev tun1\n192.168.0.0/16 dev tun2\n";
        assertEquals("no address range was free for its network", ModelServer.makeNetwork().why());
        assertTrue(machine.networks.isEmpty());
        // rootless Docker, or Docker in a virtual machine: the network is made, the machine has no route to it, and it is taken away again
        machine.routes = HOME_ROUTES; machine.bridgesRouted = false;
        made = ModelServer.makeNetwork();
        assertNull(made.shut()); assertTrue(made.why().startsWith("this machine has no route to its own Docker networks (rootless Docker, or Docker in a virtual machine)"), made.why());
        assertTrue(machine.networks.isEmpty() && machine.ranLine("docker", "network", "rm", NET), "nothing is left behind: " + machine.networks);
        machine.bridgesRouted = true;
        // the routes cannot be read: no range is guessed
        machine.ip = 127; machine.routes = "";
        assertTrue(ModelServer.makeNetwork().why().startsWith("the routes of this machine could not be read"), ModelServer.makeNetwork().why());
        machine.ip = 0; machine.routes = HOME_ROUTES;
        // a network of that name that is not one without a way out is not this program's, and is left alone
        machine.networks.put(NET, "false 172.30.0.0/16");
        made = ModelServer.makeNetwork();
        assertNull(made.shut()); assertTrue(made.why().contains("is already there and is not one this program made"), made.why());
        assertEquals("false 172.30.0.0/16", machine.networks.get(NET));
    }

    // ---- the install proves itself ----

    @Test
    void anInstallIsSetUpWithNoWayOutProvesItAndSaysSo() throws Exception {
        String out = install();
        assertEquals("true " + RANGE, machine.networks.get(NET));
        assertTrue(file("run.sh").contains("--network " + NET + " --ip 172.16.211.2 --cap-drop NET_RAW") && file("config.yaml").contains("proxy: http://172.16.211.2:8080") && file("config.yaml").contains("proxy: http://172.16.211.3:80"), file("run.sh") + file("config.yaml"));
        // the embeddings model is fetched by the installer, each file checked, and the server reads the folder
        for (String name : Embed.FILES.keySet()) assertTrue(machine.fetched.contains("https://huggingface.co/Qwen/Qwen3-Embedding-0.6B/resolve/" + Embed.REVISION + "/" + name), name + ": " + machine.fetched);
        assertTrue(file("run-embed.sh").contains("--model-id /data/" + Embed.FOLDER + " ") && file("run-embed.sh").contains(":/data:ro "), file("run-embed.sh"));
        // the proof, in its order: the control, the embeddings server alone and its container, let go, the model and its container
        assertEquals(List.of("rest", "embed shut", "rest", "complete shut", "rest"), machine.asked, "each alone on the card, and the card left free at the end, as an install always left it");
        List<String> proof = machine.ran.stream().filter(c -> c.get(0).equals("docker") && (c.get(1).equals("exec") || c.contains("--entrypoint"))).map(c -> String.join(" ", c)).toList();
        assertEquals(List.of(
                "docker run --rm --entrypoint curl ghcr.io/ggml-org/llama.cpp:server-cuda -4 -sS -o /dev/null -m 15 -A researchzosho.org -w %{remote_ip} https://huggingface.co/",
                "docker exec researchzosho-model-embed curl -sS -o /dev/null -m 8 -k -A researchzosho.org https://13.33.109.46/",
                "docker exec researchzosho-model curl -sS -o /dev/null -m 8 -k -A researchzosho.org https://13.33.109.46/",
                "docker exec researchzosho-model getent hosts huggingface.co"), proof);
        assertTrue(out.contains("The model server has no way out to the network: its containers are on a Docker network with no route to anything but this machine. Tried just now: the model answered through it, and an outside address that another container reached could not be reached from inside."), out);
        assertFalse(out.contains("could not be set up") || out.contains("looks names up"), out);
        assertEquals("shut", plan().get("network")); assertEquals(RANGE, plan().get("subnet")); assertNotNull(plan().get("network_tried"));
        assertEquals(0, machine.count("systemctl", "--user", "restart"), "nothing was stepped back");
        String status = ModelServer.status();
        assertTrue(status.contains("  network: The model server has no way out to the network: its containers are on a Docker network with no route to anything but this machine (" + NET + "). Tried on " + plan().get("network_tried") + ": the model answered through it, and an outside address could not be reached from inside.\n"), status);
        // given again, the install is as wanted: nothing is asked, nothing restarted
        machine.asked.clear();
        install();
        assertTrue(machine.asked.isEmpty() && machine.count("systemctl", "--user", "restart") == 0, machine.asked.toString());
        // uninstall takes the network with it
        ModelServer.health = base -> false;
        assertFalse(ModelServer.uninstall(true).startsWith("!"));
        assertNull(machine.networks.get(NET), "the network goes with the install that made it");
    }

    @Test
    void whenDockerLooksNamesUpForTheContainerTheInstallAndTheStatusSayIt() throws Exception {
        machine.names = 0;
        String out = install();
        assertTrue(out.contains("has no way out to the network") && out.contains("Docker on this machine still looks names up for the model server, which a program could use to send a little information out. Docker 29 does not."), out);
        assertEquals("looked-up", plan().get("network_names"));
        assertTrue(ModelServer.status().contains("still looks names up for the model server"), ModelServer.status());
    }

    // ---- or steps back ----

    @Test
    void whenTheModelDoesNotAnswerThroughItTheEarlierWayIsSetUpAndSaid() throws Exception {
        machine.modelShut = "!no answer in 660 seconds";
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(machine.ranLine("docker", "stop", "researchzosho-model") && machine.ranLine("docker", "stop", "researchzosho-model-embed") && machine.ranLine("docker", "network", "rm", NET), "the attempt's containers and network are taken away: " + machine.ran);
        assertTrue(machine.ranLine("systemctl", "--user", "restart", "researchzosho-model"), "the proxy reads the earlier files: " + machine.ran);
        assertTrue(out.contains("The model server could not be set up with no way out to the network on this machine, because the model did not answer through it (no answer in 660 seconds). It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install"), out);
        assertTrue(out.contains("Set up the earlier way, the model answered."), out);
        assertEquals(List.of("rest", "embed shut", "rest", "complete shut", "complete open", "rest"), machine.asked, "asked again the earlier way, so the person reads that it answers");
        assertEquals("open", plan().get("network")); assertEquals("unproven", plan().get("network_why"));
        String status = ModelServer.status();
        assertTrue(status.contains("  network: The model server can reach the network: on " + plan().get("network_tried") + " it could not be set up with no way out, because the model did not answer through it (no answer in 660 seconds). researchzosho model install tries again.\n"), status);
        assertEquals("http://127.0.0.1:8211", Config.get("RESEARCHZOSHO_DRIVE"), "the install is finished all the same");
        // `model install` again tries again, and when the model answers this time the install changes over
        machine.modelShut = ""; machine.asked.clear();
        String again = install();
        assertTrue(again.contains("Setting the model server of this machine up again with no way out to the network.") && again.contains("has no way out to the network"), again);
        assertEquals("shut", plan().get("network"));
        assertTrue(file("run.sh").contains("--network " + NET), file("run.sh"));
    }

    @Test
    void whenTheEmbeddingsServerAnswersNeitherWayTheCauseIsSaidToLieElsewhere() throws Exception {
        machine.embedShut = "!it returned HTTP 500: upstream command exited prematurely"; machine.embedOpen = "!it returned HTTP 500: upstream command exited prematurely";
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(out.contains("because the embeddings server did not answer through it (it returned HTTP 500: upstream command exited prematurely)"), out);
        assertTrue(out.contains("Set up the earlier way, the embeddings server did not answer either (it returned HTTP 500: upstream command exited prematurely), so the cause lies elsewhere. Its log: journalctl --user -u researchzosho-model"), out);
        assertTrue(out.contains("Set up the earlier way, the model answered."), out);
        assertEquals(List.of("rest", "embed shut", "embed open", "rest", "complete open", "rest"), machine.asked);
        // and when it answers the earlier way, the arrangement was the cause, and that is what is said
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false; machine.asked.clear();
        machine.embedOpen = "";
        out = install();
        assertTrue(out.contains("Set up the earlier way, the embeddings server answered.") && !out.contains("lies elsewhere"), out);
    }

    @Test
    void whenAnOutsideAddressAnswersFromInsideTheEarlierWayIsSetUpAndSaid() throws Exception {
        machine.inside = 0;
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(out.contains("because an outside address answered from inside the container researchzosho-model. It is set up the way earlier versions did"), out);
        assertTrue(ModelServer.status().contains("The model server can reach the network: on "), ModelServer.status());
        // any answer of the outside counts, a refused handshake too (curl's 35): only "could not connect" and "no answer in time" are a wall
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false;
        machine.inside = 7; machine.insideEmbed = 35;
        out = install();
        assertTrue(out.contains("because an outside address answered from inside the container researchzosho-model-embed."), out);
        assertEarlierWay("/data/" + Embed.FOLDER);
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false;
        machine.insideEmbed = 28;
        assertTrue(install().contains("has no way out to the network"), "no answer in time is a wall");
    }

    @Test
    void aProofThatCannotBeRunIsNoProofAndTheEarlierWayIsSetUp() throws Exception {
        // no container on the machine reaches the outside address: a silence from inside would mean nothing
        machine.control = 6;
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(out.contains("because no container on this machine reached an outside address just now, so it could not be tried (curl: (6) Could not resolve host: huggingface.co)"), out);
        assertEquals(List.of("complete open", "rest"), machine.asked, "neither server was loaded for a proof that could not be made; the model is asked the earlier way");
        // the control answered, and said no number
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false;
        machine.control = 0; machine.controlSaid = "";
        assertTrue(install().contains("so it could not be tried"));
        // the check has no curl to run inside the container: not "could not connect"
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false;
        machine.controlSaid = "13.33.109.46"; machine.inside = 127;
        out = install();
        assertTrue(out.contains("because the check could not be run inside the container researchzosho-model (OCI runtime exec failed"), out);
        assertEarlierWay("/data/" + Embed.FOLDER);
    }

    @Test
    void whenNoNetworkCanBeMadeOrAnImageCannotBeFetchedTheInstallIsTheEarlierWayFromTheStart() throws Exception {
        machine.refused = ModelServer.RANGES;
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(out.contains("The model server could not be set up with no way out to the network on this machine, because Docker did not make its network (Error response from daemon: invalid pool request"), out);
        assertEquals(List.of("complete open", "rest"), machine.asked, "nothing to prove of the way out: the model is asked for a first answer all the same, once, and let go");
        assertEquals(0, machine.count("systemctl", "--user", "restart"));
        assertTrue(ModelServer.status().contains("because Docker did not make its network"), ModelServer.status());
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false;
        machine.refused = List.of(); machine.images = false; machine.pull = 1;
        out = install();
        assertTrue(out.contains("Fetching ghcr.io/ggml-org/llama.cpp:server-cuda") && out.contains("because a program it runs could not be fetched (ghcr.io/ggml-org/llama.cpp:server-cuda: Error response from daemon: Get"), out);
        assertEarlierWay("/data/" + Embed.FOLDER);
        // and fetched, both images are there before the proof asks anything
        ModelServer.health = base -> false; ModelServer.uninstall(true); machine.install(); machine.started = false;
        machine.pull = 0;
        out = install();
        assertTrue(machine.ranLine("docker", "pull", "ghcr.io/ggml-org/llama.cpp:server-cuda") && machine.ranLine("docker", "pull", Embed.IMAGE + ":89-1.8") && out.contains("has no way out to the network"), out);
    }

    @Test
    void whenTheProxyDoesNotComeUpWithTheNewFilesTheEarlierOnesArePutBack() throws Exception {
        machine.proxyUpWhenShut = false;
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(out.contains("because the proxy did not answer at http://127.0.0.1:8211. It is set up the way earlier versions did"), out);
        assertEquals("open", plan().get("network"));
        assertEquals("http://127.0.0.1:8211", Config.get("RESEARCHZOSHO_DRIVE"));
    }

    @Test
    void aTestThatStandsInForTheMachineHasToStandInForTheModelToo() {
        ModelServer.asker = realAsker;   // the real one would ask whatever answers on this machine's port
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(new ByteArrayOutputStream()));
        assertTrue(r.startsWith("!a test that stands in for the machine has to stand in for the model's answers too"), r);
    }

    // ---- the setting ----

    @Test
    void theSettingChoosesTheEarlierWayOnPurposeAndInstallGivenAgainAppliesAChange() throws Exception {
        Config.set(ModelServer.MODEL_NETWORK, "open");
        String out = install();
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertTrue(machine.networks.isEmpty() && machine.asked.equals(List.of("complete open", "rest")) && machine.count("docker", "network", "create") == 0, "no network, no proof of it; the model asked once for a first answer: " + machine.asked + " " + machine.ran);
        assertTrue(out.contains("The setting model_network is open, so the model server is set up able to reach the network, as earlier versions did."), out);
        assertEquals("asked", plan().get("network_why"));
        assertTrue(ModelServer.status().contains("  network: The model server can reach the network, because the setting model_network is open. With it closed or unset, researchzosho model install sets it up with no way out.\n"), ModelServer.status());
        machine.asked.clear();
        install();
        assertTrue(machine.asked.isEmpty(), "given again with the setting open, it is as wanted");
        // closed: the status says how to get it, and `model install` changes it over
        Config.set(ModelServer.MODEL_NETWORK, "closed");
        assertTrue(ModelServer.status().contains("The model server can reach the network: the setting model_network was open when it was set up. researchzosho model install sets it up with no way out."), ModelServer.status());
        out = install();
        assertTrue(out.contains("has no way out to the network") && file("run.sh").contains("--network " + NET) && "shut".equals(plan().get("network")), out);
        assertFalse(plan().containsKey("network_why"), "the plan says one thing: " + plan());
        // open again: the status says the setting waits for `model install`, which turns the files back and takes the network away
        Config.set(ModelServer.MODEL_NETWORK, "open");
        assertTrue(ModelServer.status().contains("has no way out to the network") && ModelServer.status().contains("The setting model_network is open now; researchzosho model install applies it."), ModelServer.status());
        out = install();
        assertTrue(out.contains("The setting model_network is open, so the model server is set up able to reach the network"), out);
        assertEarlierWay("/data/" + Embed.FOLDER);
        assertEquals("asked", plan().get("network_why"));
        assertFalse(plan().containsKey("subnet"));
    }

    // ---- an earlier version's install ----

    /** The install as released 0.8.0 left it: its three files, its unit, its plan without a word about the network, the model's files its embeddings server fetched for itself. */
    Map<String, String> installOf080() throws Exception {
        Path dir = ModelServer.dir(); Files.createDirectories(dir);
        Path model = ModelServer.modelsDir().resolve("gpt-oss-20b-F16.gguf");
        var old = ModelServer.plan(ModelServer.Os.linux, ModelServer.rowFor(16, 16), model, dir, ModelServer.unitPath(ModelServer.Os.linux), "all", 10, false, "89-1.8");
        Map<String, String> files = new LinkedHashMap<>(ModelServer.filesOf(old));
        files.put("run.sh", files.get("run.sh").replace(" -ngl 99 ", " -ngl 99 --no-webui "));   // a flag the person added by hand
        ModelServer.writeFiles(dir, files);
        Files.createDirectories(old.unit().getParent()); Files.writeString(old.unit(), old.unitText());
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(ModelServer.rowFor(16, 16), model, "all", 10, false) + "chosen=suggested\n");
        Files.writeString(dir.resolve("previous"), "\n\n\n");
        Path snapshot = Embed.dir().resolve("models--Qwen--Qwen3-Embedding-0.6B/snapshots/0123abc");
        Files.createDirectories(snapshot);
        for (String f : List.of("config.json", "tokenizer.json", "model.safetensors")) Files.writeString(snapshot.resolve(f), "x");
        Config.set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        machine.started = true;
        return files;
    }

    @Test
    void anInstallOfAnEarlierVersionIsLeftAsItIsAndTheStatusSaysHowToChangeIt() throws Exception {
        Map<String, String> before = installOf080();
        String planBefore = file("plan.properties");
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream())), "the update changes nothing of a running model server");
        assertEquals("", ModelServer.repairStop());
        String status = ModelServer.status();
        for (var f : before.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey() + " untouched");
        assertEquals(planBefore, file("plan.properties"));
        assertTrue(machine.networks.isEmpty() && machine.asked.isEmpty() && machine.count("systemctl", "--user", "restart") == 0, machine.ran.toString());
        assertTrue(status.contains("  network: The model server can reach the network: a version before 0.8.1 set it up. researchzosho model install sets it up with no way out.\n"), status);
    }

    @Test
    void modelInstallGivenAgainChangesAnEarlierInstallOverAndKeepsWhatThePersonWrote() throws Exception {
        Map<String, String> before = installOf080();
        String out = install();
        assertTrue(out.contains("Setting the model server of this machine up again with no way out to the network. A model that is loaded now is unloaded for it.") && out.contains("has no way out to the network"), out);
        assertFalse(out.contains("already answers"), out);
        String run = file("run.sh"), embed = file("run-embed.sh");
        assertTrue(run.contains(" -ngl 99 --no-webui ") && run.contains("--network " + NET + " --ip 172.16.211.2 --cap-drop NET_RAW") && !run.contains(" -p "), "only the way out changed; the person's flag stays: " + run);
        assertTrue(embed.contains("--model-id /data/models--Qwen--Qwen3-Embedding-0.6B/snapshots/0123abc ") && embed.contains(":/data:ro ") && embed.contains("--ip 172.16.211.3"), "the embeddings server reads the copy it fetched under the earlier version, so its answers stay the ones the index was built with: " + embed);
        assertTrue(machine.fetched.isEmpty(), "nothing is downloaded for it: " + machine.fetched);
        assertTrue(machine.ranLine("systemctl", "--user", "restart", "researchzosho-model"));
        assertEquals("shut", plan().get("network")); assertEquals("suggested", plan().get("chosen")); assertEquals("gpt-oss-20b", plan().get("name"));
        assertEquals(before, ModelServer.toOpen(ModelServer.dir(), Map.of("config.yaml", file("config.yaml"), "run.sh", run, "run-embed.sh", embed.replace("--model-id /data/models--Qwen--Qwen3-Embedding-0.6B/snapshots/0123abc ", "--model-id Qwen/Qwen3-Embedding-0.6B ").replace(":/data:ro ", ":/data ").replaceFirst("(?m)^# It reads its model from the folder.*\\n", "# The model downloads into " + Embed.dir() + " on the first start.\n"))),
                "turned back and by its name again, the files are the ones 0.8.0 wrote");
    }

    @Test
    void whenTheChangeOverDoesNotHoldTheInstallGetsBackExactlyTheFilesItHad() throws Exception {
        Map<String, String> before = installOf080();
        machine.modelShut = "!it returned HTTP 502: upstream command exited prematurely";
        String out = install();
        for (var f : before.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey() + " is what it was before, to the letter");
        assertNull(machine.networks.get(NET));
        assertTrue(out.contains("because the model did not answer through it (it returned HTTP 502: upstream command exited prematurely). It is set up the way earlier versions did") && out.contains("Set up the earlier way, the model answered."), out);
        assertEquals(2, machine.count("systemctl", "--user", "restart"), "once to read the new files, once to read the old ones again");
        assertEquals("unproven", plan().get("network_why")); assertEquals("suggested", plan().get("chosen"));
        // no free range: nothing of the install is touched, and the proxy is not restarted
        machine.ran.clear(); machine.refused = ModelServer.RANGES;
        out = install();
        assertTrue(out.contains("It stays as it was, able to reach the network. To try again: researchzosho model install"), out);
        assertEquals(0, machine.count("systemctl", "--user", "restart"));
        for (var f : before.entrySet()) assertEquals(f.getValue(), file(f.getKey()));
    }

    @Test
    void anotherProgramsInstallInTheSameFolderIsLeftAsItIs() throws Exception {
        installOf080();
        Files.writeString(ModelServer.dir().resolve("run.sh"), file("run.sh").replace("--name " + ModelServer.CONTAINER, "--name other-model"));
        String run = file("run.sh"), cfg = file("config.yaml");
        String out = install();
        assertTrue(out.contains("A model server already answers at http://127.0.0.1:8211 on this machine, so the library uses that one and does not install another."), out);
        assertEquals(run, file("run.sh")); assertEquals(cfg.replace("docker stop " + ModelServer.CONTAINER + "\n    proxy", "docker stop other-model\n    proxy"), file("config.yaml").replace("docker stop " + ModelServer.CONTAINER + "\n    proxy", "docker stop other-model\n    proxy"));
        assertTrue(machine.networks.isEmpty() && machine.asked.isEmpty());
        assertTrue(ModelServer.status().contains("  network: The model server can reach the network: another program set it up, and this one leaves it as it is.\n"), ModelServer.status());
    }

    /**
     * The folder as it is found where CodeZaiku and this program share a home and a model server: CodeZaiku's own installer wrote the
     * start scripts and the service under its names (codezaiku-model), and this program's update added its embeddings server and wrote
     * its plan file beside them, which begins as this program's plan does. This program has named its container and its service
     * researchzosho-model since its first model server, so the server is another program's, and the plan file does not make it this
     * one's. While it answers, `model install` changes nothing, runs nothing and says the library uses it; the status says another
     * program set it up and that this one leaves it as it is. The control: the plan file is this program's, word for word.
     */
    @Test
    void codeZaikusModelServerInTheSharedFolderIsAnotherProgramsEvenWithThisProgramsPlanFileBesideIt() throws Exception {
        Path dir = ModelServer.dir(); Files.createDirectories(dir);
        Path model = ModelServer.modelsDir().resolve("gpt-oss-20b-F16.gguf");
        var plan = ModelServer.plan(ModelServer.Os.linux, ModelServer.rowFor(16, 16), model, dir, ModelServer.unitPath(ModelServer.Os.linux), "all", 10, false, "89-1.8");
        Map<String, String> files = new LinkedHashMap<>();
        for (var f : ModelServer.filesOf(plan).entrySet()) files.put(f.getKey(), f.getValue().replace(ModelServer.CONTAINER, "codezaiku-model"));
        ModelServer.writeFiles(dir, files);
        Path unit = ModelServer.unitPath(ModelServer.Os.linux).resolveSibling("codezaiku-model.service");
        Files.createDirectories(unit.getParent()); Files.writeString(unit, plan.unitText());
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(ModelServer.rowFor(16, 16), model, "all", 10, false) + "chosen=suggested\n");
        Config.set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        machine.started = true;
        assertTrue(file("plan.properties").startsWith("# ResearchZosho: what `model install` was told") && file("run.sh").contains("--name codezaiku-model ") && !Files.exists(ModelServer.unitPath(ModelServer.Os.linux)), "the control: the folder is of that form");
        String out = install();
        assertTrue(out.contains("A model server already answers at http://127.0.0.1:8211 on this machine, so the library uses that one and does not install another."), out);
        for (var f : files.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey() + " untouched");
        assertTrue(machine.ran.isEmpty() && machine.networks.isEmpty() && !Files.exists(ModelServer.unitPath(ModelServer.Os.linux)), "nothing run, no network, no service of this program's: " + machine.ran);
        assertTrue(ModelServer.status().contains("  network: The model server can reach the network: another program set it up, and this one leaves it as it is.\n"), ModelServer.status());
    }

    @Test
    void anInstallCutShortBeforeItsProofClaimsNothingAndIsProvenWhenGivenAgain() throws Exception {
        install();
        ModelServer.rewriteNet(ModelServer.dir(), ModelServer.shutProperties(ModelServer.Shut.of(RANGE), false, false));   // as the install leaves the plan before the proof
        assertFalse(plan().containsKey("network_tried"));
        assertTrue(ModelServer.status().contains("  network: The model server is set up with no way out to the network, but setting it up stopped before that was tried. researchzosho model install tries it.\n"), ModelServer.status());
        machine.asked.clear();
        String out = install();
        assertTrue(out.contains("has no way out to the network") && plan().containsKey("network_tried"), out);
        assertEquals(List.of("rest", "embed shut", "rest", "complete shut", "rest"), machine.asked);
    }

    @Test
    void theStatusDoesNotClaimWhatTheFilesOrTheNetworkNoLongerAre() throws Exception {
        install();
        machine.networks.put(NET, "false " + RANGE);   // made again by hand as an ordinary network
        assertTrue(ModelServer.status().contains("  network: The model server can reach the network: it was set up with no way out, and its start script or its Docker network (" + NET + ") is no longer as this program made it. researchzosho model install sets it up with no way out.\n"), ModelServer.status());
        machine.networks.put(NET, "true " + RANGE);
        assertTrue(ModelServer.status().contains("has no way out to the network"));
        machine.networks.remove(NET);   // removed (a prune): the start script makes it again, and the claim is of how the model starts
        assertTrue(ModelServer.status().contains("has no way out to the network"));
        Files.writeString(ModelServer.dir().resolve("run.sh"), file("run.sh").replace(" --network " + NET + " --ip 172.16.211.2 --cap-drop NET_RAW", " -p 127.0.0.1:8080:8080"));
        assertTrue(ModelServer.status().contains("is no longer as this program made it"), ModelServer.status());
        // where the server is a plain program, it says that
        ModelServer.os = ModelServer.Os.macos;
        assertTrue(ModelServer.status().contains("  network: On this system the model server is an ordinary program, not in a container, so nothing keeps it from the network.\n"), ModelServer.status());
        ModelServer.os = ModelServer.Os.windows;
        assertTrue(ModelServer.status().contains("an ordinary program, not in a container"), ModelServer.status());
    }

    // ---- the embeddings model's folder ----

    @Test
    void theEmbeddingsServerIsGivenItsFolderAndWhenTheFilesCannotBeFetchedItIsLeftOutUntilTheyAre() throws Exception {
        assertNull(Embed.modelFolder(), "nothing on the disk yet");
        for (var f : Embed.FILES.entrySet()) assertEquals(f.getValue(), ModelServer.sums.get(Embed.FOLDER + "/" + f.getKey()), "each file is checked against its recorded sha256");
        assertEquals("Qwen3-Embedding-0.6B-97b0c61", Embed.FOLDER);
        // the download fails: with no way out the server could not fetch for itself, so it is left out and the person is told
        ModelServer.Downloader works = ModelServer.downloader;
        ModelServer.downloader = (url, dest) -> { if (url.contains("Qwen3-Embedding")) throw new IOException("download failed: " + url); works.fetch(url, dest); };
        String out = install();
        assertTrue(out.contains("That download failed (download failed: https://huggingface.co/Qwen/Qwen3-Embedding-0.6B/resolve/" + Embed.REVISION + "/config.json). The model is installed and answers; search by meaning is off until the embeddings model is fetched, which the library tries again each time its service starts."), out);
        assertTrue(out.contains("has no way out to the network") && !out.contains("no graphics card"), out);
        assertFalse(file("config.yaml").contains("\"embed\":") || Files.exists(ModelServer.dir().resolve("run-embed.sh")), file("config.yaml"));
        assertEquals(List.of("rest", "complete shut", "rest"), machine.asked);
        // the next start of the service fetches it and adds the server, with no way out like the model
        ModelServer.downloader = works;
        assertEquals("gpt-oss-20b", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream())));
        assertTrue(file("config.yaml").contains("\"embed\":") && file("config.yaml").contains("proxy: http://172.16.211.3:80\n") && file("config.yaml").contains("proxy: http://172.16.211.2:8080\n"), file("config.yaml"));
        assertTrue(file("run-embed.sh").contains("--network " + NET + " --ip 172.16.211.3") && file("run-embed.sh").contains("--model-id /data/" + Embed.FOLDER + " "), file("run-embed.sh"));
        assertEquals("shut", plan().get("network")); assertEquals(RANGE, plan().get("subnet"));
        assertEquals("/data/" + Embed.FOLDER, Embed.modelFolder());
        // a copy the server fetched for itself is found when the installer's own is not there: the newest whole one
        Path cache = Embed.dir().resolve("models--Qwen--Qwen3-Embedding-0.6B/snapshots");
        for (String rev : List.of("aaa", "bbb")) { Files.createDirectories(cache.resolve(rev)); Files.writeString(cache.resolve(rev).resolve("config.json"), "x"); Files.writeString(cache.resolve(rev).resolve("tokenizer.json"), "x"); }
        Files.writeString(cache.resolve("aaa").resolve("model.safetensors"), "x");
        Files.delete(Embed.dir().resolve(Embed.FOLDER).resolve("model.safetensors"));
        assertEquals("/data/models--Qwen--Qwen3-Embedding-0.6B/snapshots/aaa", Embed.modelFolder(), "bbb lacks its weights");
    }

    @Test
    void theEarlierWayWithAFailedDownloadStartsTheEmbeddingsServerByItsNameAsBefore() throws Exception {
        Config.set(ModelServer.MODEL_NETWORK, "open");
        ModelServer.Downloader works = ModelServer.downloader;
        ModelServer.downloader = (url, dest) -> { if (url.contains("Qwen3-Embedding")) throw new IOException("download failed: " + url); works.fetch(url, dest); };
        String out = install();
        assertTrue(out.contains("The embeddings server fetches its model itself the first time it starts."), out);
        assertEarlierWay(null);
        assertTrue(file("run-embed.sh").contains("--model-id Qwen/Qwen3-Embedding-0.6B ") && out.contains("the model downloads once, about 1.2 GB, on the first search"), file("run-embed.sh") + out);
    }

    // ---- the folder two programs share: CodeZaiku's model server, this program beside it ----

    static final String CZ_NET = "codezaiku-model-shut", CZ_RANGE = "172.16.221.0/28";

    /**
     * CodeZaiku's model server as its own install leaves it in a home the two programs share (its code read on 2026-11-25): its start
     * script and its service under its names, its config, its plan file, written in this program's keys; with no way out ({@code shut})
     * on its own network at its own range, or the earlier way. No embeddings server: CodeZaiku installs none. The embeddings model's
     * files are on the disk, so nothing is fetched for them.
     */
    Map<String, String> codeZaikusInstall(boolean shut) throws Exception {
        Path dir = ModelServer.dir(); Files.createDirectories(dir);
        Path model = ModelServer.modelsDir().resolve("gpt-oss-20b-F16.gguf");
        Map<String, String> files = new LinkedHashMap<>();
        files.put("run.sh", "#!/bin/sh\n# gpt-oss-20b in llama.cpp, started by llama-swap on demand; $1 is the port it assigned. The flags are the measured ones.\n"
                + (shut ? "# No way out: it runs on a Docker network that has no route to anything but this machine (" + CZ_NET + ", " + CZ_RANGE + "),\n"
                        + "# may not write raw packets, and answers this machine at 172.16.221.2:8080 ($1 is not used). When the network was removed it is made again here.\n"
                        + "docker network inspect " + CZ_NET + " >/dev/null 2>&1 || docker network create --internal --subnet " + CZ_RANGE + " " + CZ_NET + " >/dev/null 2>&1\n" : "")
                + "exec docker run --rm --name codezaiku-model --gpus all " + (shut ? "--network " + CZ_NET + " --ip 172.16.221.2 --cap-drop NET_RAW" : "-p 127.0.0.1:$1:8080")
                + " -v " + model.getParent() + ":/m ghcr.io/ggml-org/llama.cpp:server-cuda \\\n  -m /m/gpt-oss-20b-F16.gguf --host 0.0.0.0 --port 8080 --jinja -c 32768 --parallel 2 -ngl 99 --flash-attn on \\\n"
                + "  --chat-template-kwargs '{\"reasoning_effort\":\"low\"}'\n");
        files.put("config.yaml", "# CodeZaiku: the model server on demand. llama-swap listens on 8211; the server starts on the first request\n"
                + "# and stops after ttl seconds idle. `codezaiku model serve status` reads it.\nhealthCheckTimeout: 600\nstartPort: 10001\nlogLevel: info\nmodels:\n"
                + "  \"gpt-oss-20b\":\n    cmd: " + dir.resolve("run.sh") + (shut ? "" : " ${PORT}") + "\n    cmdStop: docker stop codezaiku-model\n"
                + "    proxy: " + (shut ? "http://172.16.221.2:8080" : "http://127.0.0.1:${PORT}") + "\n    ttl: 1200\n"
                + "    aliases: [\"local-model\", \"gpt-oss-20b-F16.gguf\", \"/m/gpt-oss-20b-F16.gguf\"]\n");
        files.put("plan.properties", "# CodeZaiku: what `model serve install` was told, and which way the model server is set up\nname=gpt-oss-20b\nfile=" + model
                + "\nctx=32768\nparallel=2\nextra=--chat-template-kwargs '{\"reasoning_effort\":\"low\"}'\ngpus=all\nidle_minutes=20\nshare=false\n"
                + (shut ? "network=shut\nsubnet=" + CZ_RANGE + "\nnetwork_tried=2026-11-25\n" : "network=open\nnetwork_why=asked\nnetwork_tried=2026-11-25\n"));
        files.put("previous", "\n\n");
        ModelServer.writeFiles(dir, files);
        Path unit = ModelServer.unitPath(ModelServer.Os.linux).resolveSibling("codezaiku-model.service");
        Files.createDirectories(unit.getParent());
        Files.writeString(unit, "[Unit]\nDescription=CodeZaiku: the model server on demand (llama-swap)\n\n[Service]\nExecStart=" + dir.resolve("llama-swap") + " --config " + dir.resolve("config.yaml") + " --listen 127.0.0.1:8211\n");
        Path snapshot = Embed.dir().resolve("models--Qwen--Qwen3-Embedding-0.6B/snapshots/0123abc");
        Files.createDirectories(snapshot);
        for (String f : List.of("config.json", "tokenizer.json", "model.safetensors")) Files.writeString(snapshot.resolve(f), "x");
        if (shut) machine.networks.put(CZ_NET, "true " + CZ_RANGE);
        Config.set("RESEARCHZOSHO_DRIVE", ModelServer.URL);
        machine.started = true;
        return files;
    }

    @Test
    void theStatusOfAModelServerAnotherProgramSetUpIsReadFromItsStartScriptAndAdvisesNothingOfThisProgramsForIt() throws Exception {
        Map<String, String> theirs = codeZaikusInstall(true);
        String said = ModelServer.wayOutSaid();
        assertEquals("Another program set the model server up, and this one leaves it as it is. By its start script the model is on a Docker network of its own (" + CZ_NET + "), with no port of this machine published.", said);
        assertFalse(said.contains("researchzosho model install") || said.contains("no longer as this program made it"), "a command that would do nothing there is not advised: " + said);
        assertEquals("", ModelServer.changeOver(new PrintStream(new ByteArrayOutputStream())), "and `model install` changes nothing of it");
        for (var f : theirs.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey());
        assertTrue(machine.ran.stream().noneMatch(c -> c.get(0).equals("docker")), "read from the files: " + machine.ran);
        // set up by it the earlier way, it can reach the network, and that is what is said
        Files.writeString(ModelServer.dir().resolve("run.sh"), theirs.get("run.sh").replace("--network " + CZ_NET + " --ip 172.16.221.2 --cap-drop NET_RAW", "-p 127.0.0.1:$1:8080"));
        assertEquals("The model server can reach the network: another program set it up, and this one leaves it as it is.", ModelServer.wayOutSaid());
        // on a network the script does not make with --internal, it is not said to have no way out
        Files.writeString(ModelServer.dir().resolve("run.sh"), theirs.get("run.sh").replace("docker network create --internal", "docker network create"));
        assertEquals("The model server can reach the network: another program set it up, and this one leaves it as it is.", ModelServer.wayOutSaid());
    }

    @Test
    void besideAnotherProgramsModelWithNoWayOutTheEmbeddingsServerHasNoneEitherOnANetworkOfThisProgramsOwn() throws Exception {
        Map<String, String> theirs = codeZaikusInstall(true);
        assertEquals("gpt-oss-20b", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream())));
        String y = file("config.yaml"), embed = file("run-embed.sh");
        assertTrue(y.startsWith(theirs.get("config.yaml")), "the other program's lines stay as they were, the model's address with them: " + y);
        assertTrue(y.substring(theirs.get("config.yaml").length()).startsWith("  \"embed\":\n    cmd: " + ModelServer.dir().resolve("run-embed.sh") + "\n    cmdStop: docker stop researchzosho-model-embed\n    proxy: http://172.16.211.3:80\n"), y);
        assertTrue(y.endsWith("groups:\n  \"embedding\":\n    swap: false\n    exclusive: false\n    persistent: true\n    members: [\"embed\"]\n"), y);
        assertTrue(embed.contains("docker network create --internal --subnet " + RANGE + " " + NET + " ") && embed.contains("--network " + NET + " --ip 172.16.211.3 --cap-drop NET_RAW") && !embed.contains(" -p "), embed);
        assertFalse(embed.contains(CZ_NET) || embed.contains("172.16.221."), "nothing of the other program's network or range: " + embed);
        assertEquals("true " + RANGE, machine.networks.get(NET), "this program's own network, on a range of its own");
        assertEquals("true " + CZ_RANGE, machine.networks.get(CZ_NET), "the other program's network as it was");
        assertTrue(machine.ran.stream().noneMatch(c -> String.join(" ", c).contains(CZ_NET)), "no command named the other program's network: " + machine.ran);
        for (String f : List.of("run.sh", "plan.properties")) assertEquals(theirs.get(f), file(f), f + ": the other program's, untouched (its slot and its plan lines too)");
        assertTrue(machine.ranLine("systemctl", "--user", "restart", "codezaiku-model"), "the proxy that runs this folder rereads its config: " + machine.ran);
        assertEquals(ModelServer.URL, Config.stored("RESEARCHZOSHO_EMBED"));
        assertTrue(file("previous").startsWith(theirs.get("previous")), "the first two lines of the file both write stay; the third is this program's, the embeddings setting before");
        // the other program removes its network (its uninstall, or its change to the earlier way): this program's embeddings server is not on it
        machine.networks.remove(CZ_NET);
        assertEquals("true " + RANGE, machine.networks.get(NET));
        // the next start of the service changes nothing: the embeddings server's idle time is the only line of this program's to set, and it is set
        machine.ran.clear();
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream())));
        assertEquals(y, file("config.yaml"));
        assertTrue(machine.ran.isEmpty(), machine.ran.toString());
    }

    @Test
    void whenThisProgramCannotMakeANetworkOfItsOwnTheEmbeddingsServerIsNotAddedAndThatIsSaid() throws Exception {
        Map<String, String> theirs = codeZaikusInstall(true);
        machine.refused = ModelServer.RANGES;
        String r = ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream()));
        assertTrue(r.startsWith("!the embeddings server was not added beside the model server another program set up with no way out to the network, because Docker did not make its network (Error response from daemon: invalid pool request"), r);
        assertTrue(r.endsWith("; search by meaning stays off, and the next start of the service tries again"), r);
        for (var f : theirs.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey());
        assertFalse(Files.exists(ModelServer.dir().resolve("run-embed.sh")));
        assertNull(Config.stored("RESEARCHZOSHO_EMBED"), "search by meaning is not set on: a search goes by words, as it says");
    }

    @Test
    void besideAnotherProgramsModelThatCanReachTheNetworkTheEmbeddingsServerIsAddedTheEarlierWayAndTheModelsLinesStay() throws Exception {
        Map<String, String> theirs = codeZaikusInstall(false);
        assertEquals("gpt-oss-20b", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream())));
        assertTrue(file("config.yaml").startsWith(theirs.get("config.yaml")) && file("config.yaml").contains("  \"embed\":\n    cmd: " + ModelServer.dir().resolve("run-embed.sh") + " ${PORT}\n"), file("config.yaml"));
        assertTrue(file("run-embed.sh").contains(" -p 127.0.0.1:$1:80 "), file("run-embed.sh"));
        assertTrue(machine.networks.isEmpty() && machine.count("docker", "network", "create") == 0, machine.ran.toString());
        for (String f : List.of("run.sh", "plan.properties")) assertEquals(theirs.get(f), file(f), f);
    }

    @Test
    void anUninstallBesideAnotherProgramsModelServerTakesAwayOnlyWhatThisProgramPutThere() throws Exception {
        Map<String, String> theirs = codeZaikusInstall(true);
        ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream()));
        assertTrue(Files.exists(ModelServer.dir().resolve("run-embed.sh")) && machine.networks.containsKey(NET), "the control: this program's embeddings server is beside it");
        machine.ran.clear();
        String r = ModelServer.uninstall(false);
        assertEquals("the model server in " + ModelServer.dir() + " is another program's, so it stays and the library goes on using it; this program's embeddings server beside it is removed; embeddings off (search by words)", r);
        for (String f : List.of("run.sh", "config.yaml", "plan.properties")) assertEquals(theirs.get(f), file(f), f + ": the other program's, as it was before this program added anything");
        assertTrue(file("previous").startsWith(theirs.get("previous")), file("previous"));
        assertFalse(Files.exists(ModelServer.dir().resolve("run-embed.sh")));
        assertNull(machine.networks.get(NET), "this program's network goes");
        assertEquals("true " + CZ_RANGE, machine.networks.get(CZ_NET), "the other program's stays");
        assertTrue(machine.ranLine("systemctl", "--user", "restart", "codezaiku-model") && machine.ranLine("docker", "stop", ModelServer.EMBED_CONTAINER), machine.ran.toString());
        assertTrue(machine.ran.stream().noneMatch(c -> c.contains("disable") || c.contains("codezaiku-model") && c.get(0).equals("docker")), "the other program's service and container are not touched: " + machine.ran);
        assertTrue(Files.exists(ModelServer.unitPath(ModelServer.Os.linux).resolveSibling("codezaiku-model.service")));
        assertEquals(ModelServer.URL, Config.get("RESEARCHZOSHO_DRIVE"), "the library goes on using the model server that stays");
        assertEquals("off", Config.stored("RESEARCHZOSHO_EMBED"));
        // and `model switch`, an uninstall and an install, is not this program's to do there either
        assertTrue(ModelServer.switchTo("qwen3.5-9b", new PrintStream(new ByteArrayOutputStream())).startsWith("!the model server here is another program's"));
        for (String f : List.of("run.sh", "config.yaml", "plan.properties")) assertEquals(theirs.get(f), file(f), f);
    }

    @Test
    void anUninstallOfThisProgramsOwnModelServerRemovesWhatItMadeAndAFolderOnlyWhenNothingElseIsInIt() throws Exception {
        install();
        Path dir = ModelServer.dir();
        Files.writeString(dir.resolve("notes.txt"), "written by another program");
        ModelServer.health = base -> false;
        String r = ModelServer.uninstall(true);
        assertTrue(r.endsWith("; the folder " + dir + " stays, since it holds what this program did not make (notes.txt). " + ModelServer.LINGER_OFF), r);
        try (var left = Files.list(dir)) { assertEquals(List.of("notes.txt"), left.map(p -> p.getFileName().toString()).toList(), "what it made is gone, the other file stays"); }
        assertNull(machine.networks.get(NET));
        // with nothing else in it the folder goes too
        Files.delete(dir.resolve("notes.txt"));
        machine.install(); machine.started = false;
        install();
        ModelServer.health = base -> false;
        assertFalse(ModelServer.uninstall(true).contains("stays, since"));
        assertFalse(Files.exists(dir));
    }

    // ---- a model that does not start (2026-12-03: a 4 GB card, the install said "Done") ----

    /** What llama.cpp's server said, last, when it was started by hand on the machine of 2026-12-03. */
    static final String OUT_OF_MEMORY = "E ggml_backend_cuda_buffer_type_alloc_buffer: allocating 1346.03 MiB on device 0: cudaMalloc failed: out of memory\n"
            + "E llama_init_from_model: failed to initialize the context: failed to allocate compute pp buffers\n"
            + "E srv  server_run_i: exiting due to model loading error\n";
    static final String PREMATURE = "!it returned HTTP 500: unspecific error: upstream command exited prematurely";

    String installFails() {
        var out = new ByteArrayOutputStream();
        String r = ModelServer.install(null, "all", 10, false, new PrintStream(out, true));
        assertTrue(r.startsWith("!"), r + "\n" + out);
        return r.substring(1) + "\n----\n" + out;
    }

    @Test
    void aModelThatAnswersNeitherWayIsAFailedInstallThatLeavesNothingRunningOrSetToStartAndSaysWhy() throws Exception {
        // the card is free when the install chooses; once the model is asked, a desktop holds all but 3.6 GB of it
        machine.modelShut = PREMATURE; machine.modelOpen = PREMATURE; machine.startSays = OUT_OF_MEMORY; machine.freeWhenAsked = 3686;
        Config.set("RESEARCHZOSHO_DRIVE", "http://192.168.1.30:8080");   // a drive the person had set: it stays
        String said = installFails(), r = said.substring(0, said.indexOf("\n----\n")), out = said.substring(said.indexOf("\n----\n") + 6);
        Path dir = ModelServer.dir(), models = home.resolve("models");
        assertEquals("it did not start, because it does not fit in the graphics card's memory: the card has 16 GB, 3.6 GB of it free now, and the model's program ran out of it while it started "
                + "(allocating 1346.03 MiB on device 0: cudaMalloc failed: out of memory). Nothing of the model server is left running or set to start, and the library's settings are as they were. "
                + "The model files in " + models + " stay, so another try does not download them again. To try again when more of the card is free: researchzosho model install. "
                + "To use a model that runs on another machine instead: researchzosho model use <its address>", r);
        // nothing that says it worked, and nothing that blames the way out
        for (String no : List.of("Done.", "The library is set to use it", "could not be set up with no way out", "so it can reach the network", "search by meaning is on"))
            assertFalse(out.contains(no), no + ": " + out);
        assertTrue(out.contains("The model did not answer with no way out to the network (it returned HTTP 500: unspecific error: upstream command exited prematurely). It is asked once more, set up the way earlier versions did, which can reach the network, to see whether that was the cause."), out);
        assertEquals(List.of("rest", "embed shut", "rest", "complete shut", "complete open"), machine.asked, "asked the earlier way, and nothing after it did not answer there");
        // the settings as they were: the drive the person had, no model and no embeddings of this install
        assertEquals("http://192.168.1.30:8080", Config.get("RESEARCHZOSHO_DRIVE"));
        assertNull(Config.stored("RESEARCHZOSHO_MODEL")); assertNull(Config.stored("RESEARCHZOSHO_EMBED"));
        // nothing running or set to start: the service disabled and its unit gone, the network gone, the containers stopped
        assertTrue(machine.ranLine("systemctl", "--user", "disable", "--now", "researchzosho-model") && !Files.exists(ModelServer.unitPath(ModelServer.Os.linux)), machine.ran.toString());
        assertTrue(machine.networks.isEmpty() && machine.ranLine("docker", "stop", "researchzosho-model"), machine.ran.toString());
        assertFalse(machine.started, "the proxy is stopped");
        // the reason was read from the model's program, started once by its own script with no port given, after the proxy stopped
        int disabled = indexOf("systemctl", "--user", "disable", "--now", "researchzosho-model"), startedOnce = indexOf(dir.resolve("run.sh").toString(), "");
        assertTrue(disabled >= 0 && startedOnce > disabled, "the proxy is stopped before the model is started once: " + machine.ran);
        assertEquals(OUT_OF_MEMORY, Files.readString(dir.resolve(ModelServer.START_LOG)));
        // of its own folder only what was downloaded and what says why stays; the model's files stay where they are
        try (var left = Files.list(dir)) { assertEquals(List.of("last-try.properties", "llama-swap", "model-start.log"), left.map(p -> p.getFileName().toString()).sorted().toList()); }
        assertTrue(Files.exists(models.resolve("gpt-oss-20b-F16.gguf")) && Files.isDirectory(Embed.dir().resolve(Embed.FOLDER)), "the downloads stay");
        // `model` says there is none, and why the last try did not work
        String status = ModelServer.status();
        assertTrue(status.contains("  drive: http://192.168.1.30:8080\n  no model server of this machine's own (`researchzosho model install` sets one up)\n  last try: on ") && status.contains(" `researchzosho model install` did not work: the model did not start, because it does not fit in the graphics card's memory: the card has 16 GB, 3.6 GB of it free now") && status.endsWith(". researchzosho model install tries again.\n"), status);
        assertFalse(status.contains("network:") || status.contains("model: gpt-oss"), status);
        // a second try downloads nothing again, and fails the same way
        int fetched = machine.fetched.size(); machine.asked.clear(); machine.freeMiB = 16380;
        assertTrue(installFails().startsWith("it did not start, because it does not fit in the graphics card's memory"));
        assertEquals(fetched, machine.fetched.size(), "nothing downloaded again: " + machine.fetched);
        // uninstall removes what was left, and says what it was
        String u = ModelServer.uninstall(true);
        assertEquals("no model server of this program's is set up here; what an install or an uninstall before this one left in " + dir + " is removed, and the model files in " + models + " stay", u);
        assertFalse(Files.exists(dir));
        assertEquals("http://192.168.1.30:8080", Config.get("RESEARCHZOSHO_DRIVE"));
        assertEquals("no model server of this program's is set up here, so there was nothing to remove", ModelServer.uninstall(true));
        // and once that model answers, the next install works, and leaves nothing of a try that failed before it
        machine.freeMiB = 16380;
        installFails();
        assertTrue(Files.exists(dir.resolve(ModelServer.LAST_TRY)), "the control");
        machine.modelShut = ""; machine.modelOpen = ""; machine.freeMiB = 16380;
        assertTrue(install().contains("Done."));
        assertFalse(Files.exists(dir.resolve(ModelServer.LAST_TRY)) || Files.exists(dir.resolve(ModelServer.START_LOG)));
        assertFalse(ModelServer.status().contains("last try"), ModelServer.status());
        assertEquals(ModelServer.URL, Config.get("RESEARCHZOSHO_DRIVE"));
    }

    int indexOf(String... words) { return machine.ran.indexOf(List.of(words)); }

    @Test
    void aFailedInstallOverOneWhoseProxyWasDownPutsTheSettingsBackAsUninstallWould() throws Exception {
        Config.set("RESEARCHZOSHO_DRIVE", "http://192.168.1.30:8080");
        install();
        assertEquals(ModelServer.URL, Config.get("RESEARCHZOSHO_DRIVE"), "the control: the library uses the install");
        machine.started = false;   // its proxy does not answer now, so `model install` sets it up afresh
        machine.modelShut = PREMATURE; machine.modelOpen = PREMATURE; machine.startSays = OUT_OF_MEMORY;
        String r = installFails();
        assertTrue(r.contains("Nothing of the model server is left running or set to start, and the library's settings are as they were before a model server was set up here (the drive is back to http://192.168.1.30:8080; embeddings off (search by words)). "), r);
        assertEquals("http://192.168.1.30:8080", Config.get("RESEARCHZOSHO_DRIVE"), "never pointed at a model server that is gone");
        assertEquals("off", Config.stored("RESEARCHZOSHO_EMBED"));
    }

    @Test
    void aSwitchToAModelThatDoesNotStartDoesNotSayTheModelWasNotChanged() throws Exception {
        install();
        machine.modelShut = PREMATURE; machine.modelOpen = PREMATURE; machine.startSays = OUT_OF_MEMORY;
        var out = new ByteArrayOutputStream();
        assertEquals(1, ModelServer.command(new String[]{"switch", "qwen3.5-9b"}, 0, new PrintStream(out, true)));
        assertTrue(out.toString().contains("  The model could not be switched: it did not start, because it does not fit in the graphics card's memory"), "the switch's uninstall took the model it had: " + out);
        assertFalse(out.toString().contains("The model was not changed"), out.toString());
        // a switch that fails before its uninstall changed nothing, and says so as before
        machine.install(); machine.started = false; machine.modelShut = ""; machine.modelOpen = "";
        install();
        out.reset();
        assertEquals(1, ModelServer.command(new String[]{"switch", "no-such-model"}, 0, new PrintStream(out, true)));
        assertTrue(out.toString().startsWith("  The model was not changed: no model called no-such-model"), out.toString());
    }

    @Test
    void anInstallWhoseProxyDoesNotAnswerIsTakenOutAgainToo() throws Exception {
        Config.set(ModelServer.MODEL_NETWORK, "open");
        ModelServer.health = base -> false;   // the proxy never answers
        String r = installFails();
        assertTrue(r.startsWith("the model server did not start, because the proxy did not answer at http://127.0.0.1:8211 within 30 s (its log: journalctl --user -u researchzosho-model). Nothing of the model server is left running or set to start"), r);
        assertTrue(machine.ranLine("systemctl", "--user", "disable", "--now", "researchzosho-model") && !Files.exists(ModelServer.unitPath(ModelServer.Os.linux)), machine.ran.toString());
        assertFalse(machine.ran.stream().anyMatch(c -> c.get(0).endsWith("run.sh")), "the model was never asked: its program is not started for a reason");
        assertFalse(Files.exists(ModelServer.dir().resolve("config.yaml")) || Files.exists(ModelServer.dir().resolve("plan.properties")));
    }

    @Test
    void anEarlierInstallWhoseModelAnswersNeitherWayKeepsItsFilesAndItsPlanAndTheLibraryIsNotPointedAtIt() throws Exception {
        Map<String, String> before = installOf080();
        String planBefore = file("plan.properties");
        Config.set("RESEARCHZOSHO_DRIVE", "http://192.168.1.30:8080");
        machine.modelShut = PREMATURE; machine.modelOpen = PREMATURE; machine.startSays = "E gguf_init_from_file: failed to open GGUF file '/m/gpt-oss-20b-F16.gguf' (No such file or directory)\n";
        String said = installFails(), r = said.substring(0, said.indexOf("\n----\n")), out = said.substring(said.indexOf("\n----\n") + 6);
        assertEquals("it does not start, because the model's program could not read the model file (failed to open GGUF file '/m/gpt-oss-20b-F16.gguf' (No such file or directory)). "
                + "It may have been moved, deleted or not fully downloaded. The model server stays set up as it was, and the library's settings are as they were. "
                + "To try again: researchzosho model install (it downloads the file again when it is not there)", r);
        for (var f : before.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey() + " is what it was, to the letter");
        assertEquals(planBefore, file("plan.properties"), "no line says it can reach the network because of a model that does not start");
        assertFalse(out.contains("could not be set up with no way out"), out);
        assertEquals("http://192.168.1.30:8080", Config.get("RESEARCHZOSHO_DRIVE"), "the library is not pointed at a model that does not start");
        int stopped = indexOf("systemctl", "--user", "stop", "researchzosho-model"), once = indexOf(ModelServer.dir().resolve("run.sh").toString(), "");
        assertTrue(stopped >= 0 && once > stopped && machine.ran.lastIndexOf(List.of("systemctl", "--user", "restart", "researchzosho-model")) > once, "stopped for the start once, and started again after: " + machine.ran);
        // set up with no way out by an install cut short before its proof: its no-way-out files and its plan lines come back as they were
        machine.modelShut = ""; machine.modelOpen = "";
        install();   // the model answers again: changed over and proven
        assertEquals("shut", plan().get("network"));
        machine.modelShut = PREMATURE; machine.modelOpen = PREMATURE;
        ModelServer.rewriteNet(ModelServer.dir(), ModelServer.shutProperties(ModelServer.Shut.of(RANGE), false, false));
        Map<String, String> shutFiles = Map.of("config.yaml", file("config.yaml"), "run.sh", file("run.sh"));
        String shutPlan = file("plan.properties");
        assertTrue(installFails().startsWith("it does not start, because"));
        for (var f : shutFiles.entrySet()) assertEquals(f.getValue(), file(f.getKey()), f.getKey());
        assertEquals(shutPlan, file("plan.properties"));
        assertEquals("shut", plan().get("network"));
    }

    @Test
    void theReasonIsReadFromTheModelsProgramAndSaidForAPerson() {
        Path log = Path.of("/home/user/.researchzosho/model/model-start.log");
        machine.freeMiB = 3686;
        var oom = ModelServer.whyNotStarted(new ModelServer.Result(1, "I loading the model\n" + OUT_OF_MEMORY), "it returned HTTP 500", log);
        assertEquals("it does not fit in the graphics card's memory: the card has 16 GB, 3.6 GB of it free now, and the model's program ran out of it while it started (allocating 1346.03 MiB on device 0: cudaMalloc failed: out of memory)", oom.because());
        var vulkan = ModelServer.whyNotStarted(new ModelServer.Result(1, "ggml_vulkan: Device memory allocation of size 1411383296 failed.\nggml_vulkan: Requested buffer size exceeds device memory allocation limit: ErrorOutOfDeviceMemory\n"), "x", log);
        assertTrue(vulkan.because().startsWith("it does not fit in the graphics card's memory") && vulkan.because().endsWith("(Requested buffer size exceeds device memory allocation limit: ErrorOutOfDeviceMemory)"), vulkan.because());
        var file = ModelServer.whyNotStarted(new ModelServer.Result(1, "E llama_model_load: error loading model: tensor 'blk.0.attn_q.weight' data is not within the file bounds\n"), "x", log);
        assertEquals("the model's program could not read the model file (error loading model: tensor 'blk.0.attn_q.weight' data is not within the file bounds). It may have been moved, deleted or not fully downloaded", file.because());
        var card = ModelServer.whyNotStarted(new ModelServer.Result(125, "docker: Error response from daemon: could not select device driver \"\" with capabilities: [[gpu]].\n"), "x", log);
        assertTrue(card.because().startsWith("the model's program could not use the graphics card from inside its container (Error response from daemon: could not select device driver"), card.because());
        var cudaGone = ModelServer.whyNotStarted(new ModelServer.Result(1, "ggml_cuda_init: failed to initialize CUDA: no CUDA-capable device is detected\nE failed to allocate buffer\n"), "x", log);
        assertTrue(cudaGone.because().startsWith("the model's program could not use the graphics card"), "a card the container cannot see comes first: " + cudaGone.because());
        var unknown = ModelServer.whyNotStarted(new ModelServer.Result(1, "I something\nE srv  load_model: the chat template is not supported\n"), "x", log);
        assertEquals("of something this program does not recognise: the last thing the model's program said was \"E srv  load_model: the chat template is not supported\", and all it said is in " + log, unknown.because());
        assertEquals("To try again: researchzosho model install", unknown.then());
        assertEquals("it did not answer when it was asked (no answer in 660 seconds), and started once more by itself it was still loading after 120 seconds: it may only be slow to load",
                ModelServer.whyNotStarted(new ModelServer.Result(-1, "run.sh gave no answer in 120 s and was stopped"), "no answer in 660 seconds", log).because());
        assertEquals("it did not answer when it was asked (it returned HTTP 500), and started once more by itself it stopped without a word",
                ModelServer.whyNotStarted(new ModelServer.Result(1, ""), "it returned HTTP 500", log).because());
        // the proxy's answer is taken out of the proof's words in whichever language they were said, so the waiting line says it once
        assertEquals("it returned HTTP 500", ModelServer.within("das Modell hat über den Proxy nicht geantwortet (it returned HTTP 500)", "das Modell hat über den Proxy nicht geantwortet ({0})"));
        assertEquals("it returned HTTP 500", ModelServer.within("モデルがプロキシ経由で応答しなかった（it returned HTTP 500）", "モデルがプロキシ経由で応答しなかった（{0}）"));
        assertEquals("an outside address answered", ModelServer.within("an outside address answered", "the model did not answer through it ({0})"), "words not made from the form stay as they are");
    }

    @Test
    void aCardTextEmbeddingsInferenceHasNoVersionForIsSaidAsThatNotAsNoCard() throws Exception {
        machine.computeCap = "6.1";
        String out = install();
        assertTrue(out.contains("  The embeddings server (which lets the library search by meaning) is not installed, because the program it runs in, Text Embeddings Inference, has no version for this machine's kind of graphics card (compute capability 6.1). The library searches by words instead. If another machine runs one, point the setting RESEARCHZOSHO_EMBED at it."), out);
        assertFalse(out.contains("no graphics card that Docker can use") && out.contains("Done."), out);
        String status = ModelServer.status();
        assertTrue(status.contains("  embeddings: none beside it: the program it runs in, Text Embeddings Inference, has no version for this machine's kind of graphics card (compute capability 6.1) (RESEARCHZOSHO_EMBED can point elsewhere)\n"), status);
        assertFalse(status.contains("no card docker can use"), status);
        // a driver whose nvidia-smi cannot say the card's kind
        machine.computeCap = null;
        assertTrue(ModelServer.status().contains("  embeddings: none beside it: nvidia-smi did not say which kind of graphics card this is (its compute capability)"), ModelServer.status());
        // and a machine with no card at all still says that
        assertEquals("this machine has no graphics card that Docker can use", noCard());
    }

    String noCard() {
        ModelServer.Runner was = ModelServer.runner;
        try { ModelServer.runner = cmd -> cmd.get(0).equals("nvidia-smi") ? new ModelServer.Result(127, "nvidia-smi: not found") : machine.run(cmd); return ModelServer.embedFor(ModelServer.Os.linux).whyNot(); }
        finally { ModelServer.runner = was; }
    }

    @Test
    void dockersPullSaysNothingOfItsOwnBetweenTheProgramsSentences() {
        var b = ModelServer.dockerPull("ghcr.io/ggml-org/llama.cpp:server-cuda");
        assertEquals(List.of("docker", "pull", "ghcr.io/ggml-org/llama.cpp:server-cuda"), b.command());
        assertTrue(b.redirectErrorStream(), "its errors come back to the program");
        assertEquals("PIPE", b.redirectOutput().toString(), "and nothing of it goes to the terminal");
        // its lines as it writes them where there is no terminal (2026-12-03): one line of the program's own counts what has come
        var seen = new ModelServer.Pulled();
        for (String line : List.of("server-cuda: Pulling from ggml-org/llama.cpp", "5a7813e071bf: Already exists ", "ef0b3fa01750: Pulling fs layer ", "1154cb8ac7b5: Pulling fs layer ")) seen.read(line);
        assertNull(seen.said(), "nothing to count before Docker gives a size");
        seen.read("1154cb8ac7b5: Downloading [>                                                  ]  540.7kB/224.9MB");
        seen.read("ef0b3fa01750: Downloading [=>                                                 ]  13.93MB/262MB");
        assertEquals("0.0 / 0.5 GB", seen.said());
        seen.read("1154cb8ac7b5: Download complete ");
        assertEquals("0.2 / 0.5 GB", seen.said());
        for (String line : List.of("ef0b3fa01750: Extracting [=>                                                 ]  6.685MB/262MB", "ef0b3fa01750: Pull complete ", "Digest: sha256:ee14771752d4bbddfef9acd9511660c974cd4e8f53fe2930d751dd541bbc2c99", "Status: Downloaded newer image for ghcr.io/ggml-org/llama.cpp:server-cuda")) seen.read(line);
        assertEquals("0.5 / 0.5 GB", seen.said());
        // its error is what the program's sentence says
        var failed = new ModelServer.Pulled();
        for (String line : List.of("server-cuda: Pulling from ggml-org/llama.cpp", "Error response from daemon: Get \"https://ghcr.io/v2/\": dial tcp: lookup ghcr.io: no such host")) failed.read(line);
        assertEquals("Error response from daemon: Get \"https://ghcr.io/v2/\": dial tcp: lookup ghcr.io: no such host", failed.last());
    }

    // ---- login linger and the folders the install made ----

    Path unitFolder() { return ModelServer.unitPath(ModelServer.Os.linux).getParent(); }

    @Test
    void lingerTheInstallTurnedOnIsTurnedOffByUninstallAndTheFoldersItMadeGoWhenEmpty() throws Exception {
        assertFalse(Files.exists(home.resolve(".config/systemd")), "the control: no folder of systemd's yet");
        install();
        assertTrue(machine.ranLine("loginctl", "enable-linger", System.getProperty("user.name")) && machine.linger.equals("yes"));
        assertTrue(Files.isRegularFile(ModelServer.lingerKept()), "it was off, so turning it on is kept");
        ModelServer.health = base -> false;
        String u = ModelServer.uninstall(true);
        assertTrue(u.endsWith(". Login linger, which the model server's install turned on, is off again: no service of this program's is left that needs it."), u);
        assertEquals("no", machine.linger);
        assertFalse(Files.exists(ModelServer.lingerKept()));
        assertFalse(Files.exists(home.resolve(".config/systemd")), "the three folders the install and systemctl made, empty again, are gone");
        // a folder that holds something else stays, and so does the one above it; an empty one below goes
        machine.install(); machine.started = false;
        install();
        Files.writeString(unitFolder().resolve("notes.service"), "the person's own");
        ModelServer.health = base -> false;
        ModelServer.uninstall(true);
        assertTrue(Files.isRegularFile(unitFolder().resolve("notes.service")) && !Files.exists(unitFolder().resolve("default.target.wants")), "the person's folder stays, the empty one goes");
    }

    @Test
    void lingerThatWasOnBeforeIsThePersonsAndStays() throws Exception {
        machine.linger = "yes";
        install();
        assertFalse(Files.exists(ModelServer.lingerKept()), "nothing is kept: it was on");
        ModelServer.health = base -> false;
        assertFalse(ModelServer.uninstall(true).contains("linger"));
        assertFalse(machine.ran.stream().anyMatch(c -> c.contains("disable-linger")), machine.ran.toString());
        assertEquals("yes", machine.linger);
        // when it cannot be read it may be the person's: it is not kept either
        machine.install(); machine.started = false; machine.linger = "";
        install();
        assertFalse(Files.exists(ModelServer.lingerKept()));
    }

    @Test
    void lingerStaysOnWhileAnotherServiceOfThisProgramsRunsWithItAndGoesWithAFailedInstall() throws Exception {
        install();
        Files.writeString(unitFolder().resolve("researchzosho.service"), "[Service]\nExecStart=/home/user/bin/researchzosho serve\n");   // the library's own service
        ModelServer.health = base -> false;
        String u = ModelServer.uninstall(true);
        assertFalse(u.contains("linger"), u);
        assertEquals("yes", machine.linger, "the library's service runs with it as it is");
        assertTrue(Files.exists(ModelServer.lingerKept()), "and what turned it on is kept for later");
        assertTrue(Files.isDirectory(unitFolder()), "the folder holds the library's unit: it stays");
        // with that service gone, a failed install turns it off again: it leaves nothing set to start
        Files.delete(unitFolder().resolve("researchzosho.service"));
        machine.install(); machine.started = false;
        machine.modelShut = PREMATURE; machine.modelOpen = PREMATURE; machine.startSays = OUT_OF_MEMORY;
        installFails();
        assertEquals("no", machine.linger);
        assertFalse(Files.exists(ModelServer.lingerKept()));
        assertFalse(Files.exists(unitFolder().resolve("default.target.wants")), "nor the folder this try made");
    }
}
