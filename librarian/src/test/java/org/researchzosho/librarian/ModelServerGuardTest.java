package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.PageGuard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The guard model beside the model (2026-12-03): `model install` puts it on the card the install already uses when there is room beside
 * the model, an install from before gets it at the next start of the service (or `model upgrade`, which `update now` runs on a machine that
 * serves only the model), it is proven (it answers in its own form, the model answers with it beside it, the proxy has both loaded) or
 * taken out again, and `model install --guard` sets up the guard alone. A stand-in answers for docker, nvidia-smi, the proxy and the
 * models, so nothing runs on the machine and nothing is fetched from the network.
 */
class ModelServerGuardTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Function<String, String> realLoaded = ModelServer.loaded;
    final Service.Exec realExec = Service.EXEC;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final Map<String, Long> realSizes = new HashMap<>(ModelServer.sizes);
    final String realHome = System.getProperty("user.home");
    Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    static final String RANGE = "172.16.211.0/28";
    static final String ROUTES = "default via 192.168.1.1 dev eth0 proto dhcp src 192.168.1.20 metric 100\n192.168.1.0/24 dev eth0 proto kernel scope link src 192.168.1.20\n";

    @TempDir Path home;

    /** The machine: its card's memory, Docker's networks, what the proxy has loaded, what the guard and the model answer. */
    final class Machine {
        final List<List<String>> ran = new CopyOnWriteArrayList<>();
        final Map<String, String> networks = new LinkedHashMap<>();
        final List<String> fetched = new CopyOnWriteArrayList<>(), asked = new CopyOnWriteArrayList<>();
        int cardMiB = 32_607;              // a 32 GB card: the 27B with room beside it
        boolean card = true, started;
        volatile String guardSays = "", modelSays = "";   // "": answers; "!why": does not
        volatile String running = "both";                 // what /running lists: "both", "model", "guard", "none"
        volatile CountDownLatch guardWaits = null;         // set: the guard's answer waits for it

        ModelServer.Result run(List<String> cmd) {
            ran.add(cmd);
            String c = cmd.get(0), all = String.join(" ", cmd);
            if (c.equals("ip")) {
                StringBuilder b = new StringBuilder(ROUTES);
                networks.forEach((name, net) -> { String subnet = net.split(" ")[1]; b.append(subnet).append(" dev br-6bd65cf20e25 proto kernel scope link src ").append(subnet.replaceFirst("\\.\\d+/\\d+$", ".1")).append(" linkdown\n"); });
                return new ModelServer.Result(0, b.toString());
            }
            if (c.equals("nvidia-smi")) return card ? new ModelServer.Result(0, all.contains("compute_cap") ? "8.9\n" : all.contains("name,") ? "NVIDIA RTX, " + cardMiB + "\n" : cardMiB + "\n") : new ModelServer.Result(127, "nvidia-smi: not found");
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
            ModelServer.loaded = base -> switch (running) {
                case "both" -> "{\"running\":[{\"model\":\"" + chat() + "\",\"state\":\"ready\"},{\"model\":\"guard\",\"state\":\"ready\"}]}";
                case "model" -> "{\"running\":[{\"model\":\"" + chat() + "\",\"state\":\"ready\"}]}";
                case "guard" -> "{\"running\":[{\"model\":\"guard\",\"state\":\"ready\"}]}";
                default -> "{\"running\":[]}";
            };
            ModelServer.asker = new ModelServer.Asker() {
                @Override public String complete(String base, String model, int seconds) { asked.add("complete " + model); return modelSays; }
                @Override public String embed(String base, int seconds) { asked.add("embed"); return ""; }
                @Override public void rest(String base) { asked.add("rest"); }
                @Override public String guard(String base, int seconds) {
                    asked.add("guard");
                    CountDownLatch w = guardWaits;
                    if (w != null) { try { w.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                    return guardSays;
                }
            };
        }

        String chat() { try { return ModelServer.readPlan(ModelServer.dir()).getOrDefault("name", "?"); } catch (IOException e) { return "?"; } }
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
        Service.EXEC = realExec;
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
    Map<String, String> state() { return ModelServer.guardState(ModelServer.dir()); }

    // ---- the files ----

    @Test
    void thePlanPutsTheGuardBesideTheModelOnEachSystemAndChangesNothingWithoutIt(@TempDir Path tmp) {
        Path dir = tmp.resolve("model"), models = tmp.resolve("models");
        ModelServer.Row row = ModelServer.rowFor(32, 16);
        for (ModelServer.Os os : ModelServer.Os.values()) {
            var without = ModelServer.plan(os, row, models.resolve(row.file()), dir, tmp.resolve("u"), "all", 10, false, os == ModelServer.Os.linux ? "89-1.8" : "llama", "cuda", null, null);
            var off = ModelServer.plan(os, row, models.resolve(row.file()), dir, tmp.resolve("u"), "all", 10, false, os == ModelServer.Os.linux ? "89-1.8" : "llama", "cuda", null, null, false);
            assertEquals(ModelServer.filesOf(without), ModelServer.filesOf(off), os + ": without the guard the files are as before, to the letter");
            var with = ModelServer.plan(os, row, models.resolve(row.file()), dir, tmp.resolve("u"), "all", 10, false, os == ModelServer.Os.linux ? "89-1.8" : "llama", "cuda", null, null, true);
            String y = with.configYaml();
            assertTrue(y.contains("  \"guard\":\n") && y.contains("    ttl: 300\n"), os + ": " + y);
            assertTrue(y.endsWith("  \"screening\":\n    swap: false\n    exclusive: false\n    persistent: true\n    members: [\"guard\"]\n"), os + ": its group swaps nothing out: " + y);
            assertEquals(1, y.split("\ngroups:\n", -1).length - 1, "one groups line: " + y);
            assertEquals(without.configYaml().replace("groups:\n", ""), y.replace(ModelServer.guardEntry(os, dir, models), "").replace("groups:\n", "").replace(ModelServer.guardGroup(), ""), os + ": the model's and the embeddings model's lines are as they were");
            if (os == ModelServer.Os.linux) {
                assertEquals("#!/bin/sh\n"
                        + "# The guard model (Qwen3Guard-Gen-0.6B in llama.cpp, on the same GPU as the model): it reads each page a research run fetches before the model is\n"
                        + "# asked about it. Started by llama-swap on demand beside the model; $1 is the port it assigned.\n"
                        + "exec docker run --rm --name researchzosho-model-guard --gpus all -p 127.0.0.1:$1:8080 -v " + models + ":/m ghcr.io/ggml-org/llama.cpp:server-cuda \\\n"
                        + "  -m /m/Qwen3Guard-Gen-0.6B.Q8_0.gguf --host 0.0.0.0 --port 8080 --jinja -c 12288 --parallel 2 -ngl 99\n", with.guardScript());
                assertTrue(y.contains("    cmd: " + dir.resolve("run-guard.sh") + " ${PORT}\n    cmdStop: docker stop researchzosho-model-guard\n"), y);
            } else {
                assertNull(with.guardScript());
                String server = dir.resolve("llama").resolve(os == ModelServer.Os.windows ? "llama-server.exe" : "llama-server").toString();
                assertTrue(y.contains("    cmd: " + server + " -m " + models.resolve("Qwen3Guard-Gen-0.6B.Q8_0.gguf") + " --host 127.0.0.1 --port ${PORT} --jinja -c 12288 --parallel 2 -ngl 99\n"), os + ": the same build as the embeddings model: " + y);
            }
        }
    }

    @Test
    void withNoWayOutTheGuardsContainerIsOnTheNetworkAtItsOwnAddressAndTurnsBack(@TempDir Path tmp) {
        Path dir = tmp.resolve("model"), models = tmp.resolve("models");
        var shut = ModelServer.Shut.of(RANGE);
        assertEquals("172.16.211.4", shut.guardAt());
        ModelServer.Row row = ModelServer.rowFor(32, 16);
        var open = ModelServer.plan(ModelServer.Os.linux, row, models.resolve(row.file()), dir, tmp.resolve("u"), "all", 10, false, "89-1.8", "cuda", null, null, true);
        var closed = ModelServer.plan(ModelServer.Os.linux, row, models.resolve(row.file()), dir, tmp.resolve("u"), "all", 10, false, "89-1.8", "cuda", shut, null, true);
        assertTrue(closed.guardScript().contains(" --network " + ModelServer.NETWORK + " --ip 172.16.211.4 --cap-drop NET_RAW ") && !closed.guardScript().contains(" -p "), closed.guardScript());
        assertTrue(closed.configYaml().contains("    cmd: " + dir.resolve("run-guard.sh") + "\n") && closed.configYaml().contains("    proxy: http://172.16.211.4:8080\n"), closed.configYaml());
        assertEquals(ModelServer.filesOf(open), ModelServer.toOpen(dir, ModelServer.filesOf(closed)), "turned back, to the letter");
        // the guard alone: no model's script, the same turn
        var alone = ModelServer.guardOnlyPlan(ModelServer.Os.linux, dir, tmp.resolve("u"), "all", "cuda", shut);
        assertFalse(alone.configYaml().contains("local-model"), "no model's entry: " + alone.configYaml());
        assertTrue(alone.guardScript().contains("--ip 172.16.211.4") && alone.configYaml().contains("proxy: http://172.16.211.4:8080"), alone.configYaml());
    }

    @Test
    void theGuardIsAddedToAConfigAndTakenOutWithNothingElseChanged() {
        String ours = "models:\n  \"m\":\n    cmd: x\n    ttl: 600\ngroups:\n  \"embedding\":\n    swap: false\n    members: [\"embed\"]\n";
        String entry = "  \"guard\":\n    cmd: g\n    ttl: 300\n", group = ModelServer.guardGroup();
        String added = ModelServer.withGuardAdded(ours, entry, group);
        assertEquals("models:\n  \"m\":\n    cmd: x\n    ttl: 600\n" + entry + "groups:\n  \"embedding\":\n    swap: false\n    members: [\"embed\"]\n" + group, added);
        assertEquals(ours, ModelServer.withoutGuard(added), "taken out to the letter");
        String none = "models:\n  \"m\":\n    cmd: x\n";
        assertEquals(none + entry + "groups:\n" + group, ModelServer.withGuardAdded(none, entry, group));
        assertEquals(none, ModelServer.withoutGuard(ModelServer.withGuardAdded(none, entry, group)), "the groups line goes with the only group");
        String theirs = ours + "hooks:\n  on_startup: []\n";   // a key of another program's after the groups
        assertTrue(ModelServer.withGuardAdded(theirs, entry, group).endsWith(group + "hooks:\n  on_startup: []\n"), "its group under the groups, before what follows them");
    }

    @Test
    void theRoomRule() {
        ModelServer.Row big = ModelServer.ROWS.get(0), nine = ModelServer.ROWS.stream().filter(r -> r.name().equals("qwen3.5-9b")).findFirst().orElseThrow(),
                experts = ModelServer.ROWS.stream().filter(r -> r.moe() != null).findFirst().orElseThrow();
        assertFalse(ModelServer.guardFits(big, 24), "the 27B fills a 24 GB card");
        assertTrue(ModelServer.guardFits(big, 32));
        assertTrue(ModelServer.guardFits(nine, 12)); assertFalse(ModelServer.guardFits(nine, 8));
        assertFalse(ModelServer.guardFits(experts, 16), "a layer of experts would go to RAM for it: no");
        assertTrue(ModelServer.guardFits(experts, 32), "every layer on the card with the guard beside it");
        assertEquals(2.3, ModelServer.GUARD_GB, 1e-9, "2,290 MiB measured on 2026-12-03, rounded up");
    }

    // ---- the install ----

    @Test
    void aFreshInstallWithRoomPutsTheGuardBesideTheModelProvesItAndSaysSo() throws Exception {
        String out = install();
        assertTrue(machine.fetched.contains(ModelServer.GUARD_URL), machine.fetched.toString());
        assertTrue(ModelServer.GUARD_URL.contains("/mradermacher/Qwen3Guard-Gen-0.6B-GGUF/resolve/2a59799e089fba3807d534a89c6b95bdf38ee76a/Qwen3Guard-Gen-0.6B.Q8_0.gguf"));
        assertEquals("127e8833aa16c6839613cd08df5409440302e8c61e90617914b3100f2141411a", realSums.get(ModelServer.GUARD_FILE)); assertEquals(804_753_920L, realSizes.get(ModelServer.GUARD_FILE));
        assertTrue(ModelServer.hasGuard(file("config.yaml")) && file("run-guard.sh").contains("--ip 172.16.211.4"), file("config.yaml"));
        assertTrue(out.contains("A guard model now sits beside the model on the same card") && out.contains("Tried just now: the guard model answered as it should, and the model answered with the guard loaded beside it."), out);
        assertEquals("proven", state().get("guard"));
        // the proof of no way out asked the guard and tried its container from inside; then the guard and the model with nothing let go between
        assertTrue(machine.ran.stream().anyMatch(c -> c.contains("exec") && c.contains(ModelServer.GUARD_CONTAINER)), "the guard's container tried from inside");
        List<String> after = machine.asked.subList(machine.asked.lastIndexOf("guard"), machine.asked.size());
        assertEquals(List.of("guard", "complete qwen3.8-27b"), after, "the guard, then the model, no rest between: " + machine.asked);
        assertTrue(ModelServer.status().contains("  guard: Qwen3Guard beside the model at " + ModelServer.URL), ModelServer.status());
        var pruned = new ByteArrayOutputStream();
        ModelServer.prune(false, new PrintStream(pruned, true));
        assertFalse(pruned.toString().contains(ModelServer.GUARD_FILE), "prune keeps the guard's file: " + pruned);
    }

    @Test
    void withNoRoomNothingIsFetchedForItAndThatIsSaid() throws Exception {
        machine.cardMiB = 16_380;   // gpt-oss-20b fills a 16 GB card
        String out = install();
        assertFalse(machine.fetched.contains(ModelServer.GUARD_URL));
        assertFalse(ModelServer.hasGuard(file("config.yaml")));
        assertTrue(out.contains("There is no room on the card beside the model for the guard model (it needs about 2.3 GB), so it is not added."), out);
        assertEquals("no-room", state().get("guard"));
        assertTrue(ModelServer.status().contains("  guard: none: the card has no room beside the model for it"), ModelServer.status());
        // the service's start does not say it again; `model install` given again tries again
        var again = new ByteArrayOutputStream();
        assertEquals("", ModelServer.upgrade(new PrintStream(again, true)));
        assertFalse(again.toString().contains("no room"), again.toString());
        assertTrue(install().contains("There is no room on the card beside the model"), "tried again");
    }

    @Test
    void aGuardThatDoesNotProveItselfIsTakenOutAgainAndThatIsSaid() throws Exception {
        machine.guardSays = "!its answer was not in the guard's own form: safe";
        String out = install();
        assertTrue(out.contains("The guard model was taken out again, because the guard model did not answer as it should (its answer was not in the guard's own form: safe)."), out);
        assertFalse(ModelServer.hasGuard(file("config.yaml")) || Files.exists(ModelServer.dir().resolve("run-guard.sh")));
        assertEquals("taken-out", state().get("guard"));
        assertTrue(machine.ran.stream().anyMatch(c -> c.equals(List.of("docker", "stop", ModelServer.GUARD_CONTAINER))));
        assertTrue(ModelServer.status().contains("  guard: none: it was tried on ") && ModelServer.status().contains("researchzosho model install tries again"), ModelServer.status());
        // both loaded at once, or not at all
        machine.guardSays = ""; machine.running = "model";
        assertTrue(install().contains("because the model and the guard model were not both loaded at once"), "tried again, and taken out again");
        machine.running = "both";
        assertTrue(install().contains("Tried just now: the guard model answered as it should"));
        assertTrue(ModelServer.hasGuard(file("config.yaml")));
    }

    @Test
    void anInstallFromBeforeGetsTheGuardAtTheServicesStartOnceAndTheProofDoesNotHoldTheStart() throws Exception {
        Config.set(PageGuard.DRIVE, "off"); Config.invalidate();
        String out = install();
        assertFalse(ModelServer.hasGuard(file("config.yaml")) || machine.fetched.contains(ModelServer.GUARD_URL) || out.contains("guard model"), "off: nothing fetched, nothing said: " + out);
        Config.set(PageGuard.DRIVE, ""); Config.invalidate();
        // the service's start: the guard is added, and its proof waits in the background while the start goes on
        machine.guardWaits = new CountDownLatch(1);
        var started = new ByteArrayOutputStream();
        // the proof of this start: the thread of that name that was not there before it (another test's may still be ending in this process)
        Set<Thread> before = new HashSet<>(Thread.getAllStackTraces().keySet());
        assertEquals("qwen3.8-27b", ModelServer.upgrade(new PrintStream(started, true)));
        assertTrue(ModelServer.hasGuard(file("config.yaml")) && started.toString().contains("A guard model now sits beside the model"), started.toString());
        assertEquals("added", state().get("guard"), "not proven yet: the proof waits on the guard");
        Thread proof = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("guard-proof") && !before.contains(t)).findFirst().orElseThrow();
        machine.guardWaits.countDown();
        proof.join(60_000);
        assertFalse(proof.isAlive(), "the proof ended within a minute");
        assertEquals("proven", state().get("guard"));
        // once: the next start finds it there
        int fetched = machine.fetched.size();
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true)));
        assertEquals(fetched, machine.fetched.size());
        assertEquals(1, file("config.yaml").split("\n  \"guard\":\n", -1).length - 1);
    }

    @Test
    void theGuardAloneForALibraryWhoseModelIsElsewhere() throws Exception {
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1"); Config.invalidate();
        String drive = Config.get("RESEARCHZOSHO_DRIVE");
        var out = new ByteArrayOutputStream();
        assertEquals("guard", ModelServer.installGuard(new PrintStream(out, true)), out.toString());
        String y = file("config.yaml");
        assertTrue(ModelServer.hasGuard(y) && !y.contains("local-model") && !Files.exists(ModelServer.dir().resolve("run.sh")), y);
        assertEquals("true", ModelServer.readPlan(ModelServer.dir()).get("guard_only"));
        assertEquals(drive, Config.get("RESEARCHZOSHO_DRIVE"), "the library's model stays");
        assertTrue(out.toString().contains("A guard model now runs on this machine's card at " + ModelServer.URL), out.toString());
        assertTrue(ModelServer.readPlan(ModelServer.dir()).containsKey("network_tried") && file("run-guard.sh").contains("--cap-drop NET_RAW"), "no way out, and tried");
        assertTrue(GuardFound.hasEntry(), "the library's own look finds it in the config");
        // the service's start leaves a guard alone as it is
        assertEquals("", ModelServer.upgrade(new PrintStream(new ByteArrayOutputStream(), true)));
    }

    @Test
    void aGuardAloneIsSaidAsItIsByItsInstallAndByModelStatus() throws Exception {
        // a network of that name left on the machine by an earlier install, as this program makes it: used as it is (2026-12-03, a real install)
        machine.networks.put(ModelServer.NETWORK, "true " + RANGE);
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1"); Config.invalidate();
        var out = new ByteArrayOutputStream();
        assertEquals("guard", ModelServer.installGuard(new PrintStream(out, true)), out.toString());
        String said = out.toString();
        // the install's last line is about the guard, which is what starts and stops here
        assertTrue(said.contains("  The guard model starts by itself when a page is to be checked, and stops again after " + ModelsAwake.embedIdleMinutes() + " minutes with nothing to do. The library's own model is not changed.\n"), said);
        assertFalse(said.contains("It starts by itself when a run needs it"), said);
        machine.running = "guard";
        String s = ModelServer.status();
        // no embeddings by design, not for want of a card
        assertTrue(s.contains("  embeddings: none here: this machine serves the guard model alone (RESEARCHZOSHO_EMBED can point elsewhere)\n") && !s.contains("no card docker can use"), s);
        // the way out read from the guard's own start script: no alarm
        assertTrue(s.contains("  network: The model server has no way out to the network: its containers are on a Docker network with no route to anything but this machine (" + ModelServer.NETWORK + ")"), s);
        // what is loaded is the guard, not a model this machine does not serve
        assertTrue(s.contains("  loaded now: the guard model, yes (the memory is in use)\n") && !s.contains("the model, yes"), s);
        machine.running = "none";
        assertTrue(ModelServer.status().contains("  loaded now: the guard model, no (the memory is free; the next page to check starts it)\n"), ModelServer.status());
        // `model upgrade` and `model uninstall` say the guard's server
        var up = new ByteArrayOutputStream();
        assertEquals(0, ModelServer.command(new String[]{"model", "upgrade"}, 1, new PrintStream(up, true)));
        assertEquals("  The guard model's server of this machine is up to this version.\n", up.toString());
        var gone = new ByteArrayOutputStream();
        assertEquals(0, ModelServer.command(new String[]{"model", "uninstall"}, 1, new PrintStream(gone, true)));
        assertTrue(gone.toString().startsWith("  removed the guard model's service and proxy; its file in " + ModelServer.modelsDir() + " stays"), gone.toString());
    }

    @Test
    void theWayOutIsReadFromTheStartScriptOfWhatIsServedTheModelAlone() throws Exception {
        Config.set(PageGuard.DRIVE, "off"); Config.invalidate();
        install();
        assertFalse(Files.exists(ModelServer.dir().resolve("run-guard.sh")));
        assertTrue(ModelServer.wayOutSaid().startsWith("The model server has no way out to the network"), ModelServer.wayOutSaid());
    }

    @Test
    void embeddingsLeftForLaterAreSaidSoAndNotAsForWantOfACard() throws Exception {
        // with no way out the embeddings server cannot fetch its model itself; when its download fails it is left for a later start
        Config.set(PageGuard.DRIVE, "off"); Config.invalidate();
        ModelServer.downloader = (url, dest) -> {
            if (url.contains("Embedding")) throw new IOException("download failed: no internet here");
            machine.fetched.add(url); Files.createDirectories(dest.getParent()); Files.writeString(dest, "x"); ModelServerTest.standsFor(dest);
        };
        install();
        String s = ModelServer.status();
        assertTrue(s.contains("  embeddings: none yet: its model could not be fetched when the model server was set up; the library tries again each time its service starts (RESEARCHZOSHO_EMBED can point elsewhere)\n"), s);
        assertFalse(s.contains("no card docker can use"), s);
    }

    @Test
    void theWayOutIsReadFromTheStartScriptOfWhatIsServedTheModelWithTheGuard() throws Exception {
        install();
        assertTrue(ModelServer.hasGuard(file("config.yaml")));
        assertTrue(ModelServer.wayOutSaid().startsWith("The model server has no way out to the network"), ModelServer.wayOutSaid());
        // a start script no longer as this program made it is still said
        Files.writeString(ModelServer.dir().resolve("run.sh"), file("run.sh").replace("--network " + ModelServer.NETWORK + " ", "--network host "));
        assertTrue(ModelServer.wayOutSaid().startsWith("The model server can reach the network: it was set up with no way out, and its start script"), ModelServer.wayOutSaid());
    }

    @Test
    void theGuardAloneIsNotSetUpWhereAnotherProgramsModelServerAnswersAndNothingIsChanged() throws Exception {
        // no model server of this program's here, and another program's answers at the proxy's address (it may be the library's own)
        machine.started = true;
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1"); Config.invalidate();
        String drive = Config.get("RESEARCHZOSHO_DRIVE");
        var said = new ByteArrayOutputStream();
        assertEquals(1, ModelServer.command(new String[]{"model", "install", "--guard"}, 1, new PrintStream(said, true)));
        assertEquals("  A model server this program did not set up already answers at " + ModelServer.URL + ", and this program does not change another program's server, "
                + "so no guard model was set up and nothing was changed. A guard model can be set up with this same command on another machine that this library uses as its "
                + "helpers machine, and the library finds it there by itself; or page_guard_drive and page_guard_model can name a guard model's server.\n", said.toString());
        assertFalse(said.toString().toLowerCase(Locale.ROOT).contains("stop"), "it is not told to stop that server");
        // nothing written, run, started, stopped or fetched; the library's setting as it was
        assertFalse(Files.exists(ModelServer.dir()), "no folder");
        assertEquals(List.of(), machine.ran, "no command run: no service, no container, no network");
        assertEquals(List.of(), machine.fetched);
        assertEquals(drive, Config.get("RESEARCHZOSHO_DRIVE"));
    }

    @Test
    void anotherProgramsModelServerIsUsedByPlainInstallAndUpgradeAsOnDev() throws Exception {
        machine.started = true;
        // plain `model install`: the designed case, one model server for both products on one machine
        var said = new ByteArrayOutputStream();
        assertEquals(0, ModelServer.command(new String[]{"model", "install"}, 1, new PrintStream(said, true)));
        assertTrue(said.toString().startsWith("  A model server already answers at http://127.0.0.1:8211 on this machine, so the library uses that one and does not install another.\n"), said.toString());
        assertEquals(ModelServer.URL, Config.get("RESEARCHZOSHO_DRIVE"), "the library points at it");
        assertFalse(Files.exists(ModelServer.dir().resolve("config.yaml")), "nothing installed");
        assertEquals(List.of(), machine.fetched);
        // `model upgrade` there, with nothing of this program's set up: said so, and nothing done
        var up = new ByteArrayOutputStream();
        assertEquals(0, ModelServer.command(new String[]{"model", "upgrade"}, 1, new PrintStream(up, true)));
        assertEquals("  No model server of this program's is set up on this machine, so there is nothing to bring up to this version.\n", up.toString());
    }

    @Test
    void withThisProgramsOwnInstallTheGuardAndTheUpgradeGoOnAsTodayThoughThePortIsTaken() throws Exception {
        Config.set(PageGuard.DRIVE, "off"); Config.invalidate();
        install();
        Config.set(PageGuard.DRIVE, ""); Config.invalidate();
        assertEquals("guard", ModelServer.installGuard(new PrintStream(new ByteArrayOutputStream(), true)), "added beside the model, as today");
        assertTrue(ModelServer.hasGuard(file("config.yaml")));
        var up = new ByteArrayOutputStream();
        assertEquals(0, ModelServer.command(new String[]{"model", "upgrade"}, 1, new PrintStream(up, true)));
        assertEquals("  The model server of this machine is up to this version.\n", up.toString(), "an upgrade is never refused on the port");
    }

    @Test
    void aDownloadSaysOnlyTheProgramsOwnWordsCurlItsErrorAlone() {
        // curl's command as the program builds it (never started here)
        var b = ModelServer.curl("https://example.org/guard.gguf", Path.of("/home/user/models/guard.gguf.part"));
        assertEquals(List.of("-fsSL", "-o", "/home/user/models/guard.gguf.part"), b.command().subList(1, 4), b.command().toString());
        assertFalse(b.command().contains("--progress-bar"));
        assertTrue(b.redirectErrorStream(), "curl's words come back to the program");
        assertEquals("PIPE", b.redirectOutput().toString(), "and never to the terminal");
        assertEquals("0.3 / 0.8 GB", ModelServer.comeSaid(300_000_000L, 804_753_920L));
        assertEquals("1.2 GB", ModelServer.comeSaid(1_200_000_000L, 0));
    }

    /** What a terminal shows of {@code text}: a carriage return goes back to the line's start and what follows writes over it. */
    static List<String> screen(String text) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int col = 0;
        for (char c : text.toCharArray()) {
            if (c == '\r') col = 0;
            else if (c == '\n') { lines.add(line.toString().stripTrailing()); line.setLength(0); col = 0; }
            else { if (col < line.length()) line.setCharAt(col, c); else line.append(c); col++; }
        }
        if (!line.isEmpty()) lines.add(line.toString().stripTrailing());
        return lines;
    }

    @Test
    void aDownloadsLineKeptInPlaceLeavesNothingBehindAndASmallDownloadShowsNone() {
        var said = new ByteArrayOutputStream();
        var out = new PrintStream(said, true, StandardCharsets.UTF_8);
        // the model file of the 4 GB card on 2026-12-03 (3.1 GB, its size recorded), then the next sentence
        var model = new ModelServer.Progress(out, true);
        for (long got = 0; got <= 3_100_000_000L; got += 150_000_000L) model.show(ModelServer.progressSaid(got, 3_100_000_000L));
        model.end();
        out.println("  Downloading mmproj-gemma-4-e2b-F16.gguf (about 1 GB).");
        // llama-swap, about 10 MB, its size not recorded: on that card it left "  0.0 GB" on a line of its own
        out.println("  Fetching llama-swap 255, the small program that starts the model when something needs it and stops it when nothing does.");
        var swap = new ModelServer.Progress(out, true);
        for (long got : new long[]{0, 4_000_000L, 10_400_000L}) swap.show(ModelServer.progressSaid(got, 0));
        swap.end();
        // an image Docker gave no size for (it was there already): nothing to show, and nothing written to clear
        out.println("  Fetching ghcr.io/ggml-org/llama.cpp:server-cuda, the program in a container that Docker runs here. It is several gigabytes.");
        var image = new ModelServer.Progress(out, true);
        image.show(new ModelServer.Pulled().said());
        image.end();
        out.println("  Asking the model for a first answer.");
        String text = said.toString(StandardCharsets.UTF_8);
        assertEquals(List.of("  Downloading mmproj-gemma-4-e2b-F16.gguf (about 1 GB).", "  Fetching llama-swap 255, the small program that starts the model when something needs it and stops it when nothing does.",
                "  Fetching ghcr.io/ggml-org/llama.cpp:server-cuda, the program in a container that Docker runs here. It is several gigabytes.", "  Asking the model for a first answer."), screen(text));
        assertTrue(text.contains("\r  0.0 / 3.1 GB") && text.contains("\r  3.0 / 3.1 GB"), "the large one was counted while it came");
        // after the large one's line, the small one and the image wrote nothing at all
        assertTrue(text.endsWith("  Fetching llama-swap 255, the small program that starts the model when something needs it and stops it when nothing does.\n"
                + "  Fetching ghcr.io/ggml-org/llama.cpp:server-cuda, the program in a container that Docker runs here. It is several gigabytes.\n  Asking the model for a first answer.\n"), text);
        // what is too small to count: under 0.1 GB in all, or under 0.1 GB come of a download whose size is not known
        assertNull(ModelServer.progressSaid(40_000_000L, 90_000_000L));
        assertNull(ModelServer.progressSaid(99_000_000L, 0));
        assertEquals("0.1 GB", ModelServer.progressSaid(120_000_000L, 0));
        assertEquals("0.0 / 0.1 GB", ModelServer.progressSaid(0, 100_000_000L));
        // a shorter state after a longer one leaves no tail of the longer one
        var shrink = new ByteArrayOutputStream();
        var p = new ModelServer.Progress(new PrintStream(shrink, true, StandardCharsets.UTF_8), true);
        p.show("12.5 / 12.5 GB"); p.show("0.1 GB");
        assertEquals(List.of("  0.1 GB"), screen(shrink.toString(StandardCharsets.UTF_8)));
        // where there is no terminal, nothing at all
        var none = new ByteArrayOutputStream();
        var q = new ModelServer.Progress(new PrintStream(none, true, StandardCharsets.UTF_8), false);
        q.show("0.3 / 0.8 GB"); q.end();
        assertEquals("", none.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aMachineWithNoCardGetsOnePlainSentenceAndNothingWritten() {
        machine.card = false;
        String r = ModelServer.installGuard(new PrintStream(new ByteArrayOutputStream(), true));
        assertEquals("!This machine has no graphics card, so the guard model is not set up here. Pages are checked by the model as before.", r);
        assertFalse(r.contains("processor") || ModelServer.noRoomSaid().contains("processor") || ModelServer.noRoomSaid().contains("faster") || ModelServer.noRoomSaid().contains("slower"), "nothing claimed of a speed nobody measured");
        assertFalse(Files.exists(ModelServer.dir().resolve("config.yaml")));
        assertTrue(machine.fetched.isEmpty());
    }

    @Test
    void updateNowRunsTheNewVersionsModelUpgradeOnAMachineThatServesOnlyTheModel(@TempDir Path root) throws Exception {
        List<List<String>> exec = new ArrayList<>();
        Service.EXEC = (cmd, out) -> { exec.add(cmd); return 0; };
        Updater.Layout l = new Updater.Layout(root, Service.Os.linux);
        assertEquals("", Updater.modelUpgrade(l, new PrintStream(new ByteArrayOutputStream(), true)), "no model server here: nothing");
        install();
        assertEquals("the model server was brought up to it", Updater.modelUpgrade(l, new PrintStream(new ByteArrayOutputStream(), true)));
        assertEquals(List.of(List.of(root.resolve("bin").resolve("researchzosho").toString(), "model", "upgrade")), exec);
        // the library's own service, by the file the system this runs on keeps it in (Updater.libraryServiceHere reads the real system)
        Path unit = Service.os() == Service.Os.macos ? home.resolve("Library").resolve("LaunchAgents").resolve(Service.MAC_LABEL + ".plist")
                : home.resolve(".config").resolve("systemd").resolve("user").resolve(Service.NAME + ".service");
        Files.createDirectories(unit.getParent()); Files.writeString(unit, "[Unit]\n");
        assertEquals("", Updater.modelUpgrade(l, new PrintStream(new ByteArrayOutputStream(), true)), "a library service here does it at its start");
        assertEquals(1, exec.size());
    }

    @Test
    void theHelpersMachinePassesGuardOnToItsModelServer() throws Exception {
        install();
        HelperServer.Backends b = HelperServer.backends(List.of(Helpers.Helper.GUARD), false, line -> { }, HelperCards.Choice.AS_BEFORE, false);
        assertEquals(ModelServer.URL, b.proxied().get("guard"));
        Files.writeString(ModelServer.dir().resolve("config.yaml"), ModelServer.withoutGuard(file("config.yaml")));
        List<String> said = new ArrayList<>();
        assertNull(HelperServer.backends(List.of(Helpers.Helper.GUARD), false, said::add, HelperCards.Choice.AS_BEFORE, false).proxied().get("guard"));
        assertTrue(said.get(0).startsWith("no guard model on this machine's model server"), said.toString());
    }
}
