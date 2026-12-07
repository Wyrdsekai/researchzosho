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
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The cores the model with its experts in RAM runs on. On 2026-12-04 a processor with six performance cores (5.1 GHz), eight efficiency
 * cores (4.4 GHz, 86 % of 5.1) and two low-power ones (2.5 GHz) was given fourteen cores by the rule of the day (every core at 85 % of the
 * fastest's top frequency or more), and the model wrote 10 tokens a second where its six performance cores alone wrote 26. The kernel says
 * which cores are which on such a processor; the stand-in for its two files is a folder of this test's, and lscpu is the stand-in runner's.
 */
class ModelServerCoresTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final Path realSysCpu = ModelServer.SYS_CPU;
    final String realHome = System.getProperty("user.home");

    @TempDir Path home;
    Path devices;
    String lscpu = "";
    boolean noLscpu;
    final List<List<String>> ran = new ArrayList<>();

    @BeforeEach void standIn() throws Exception {
        devices = Files.createDirectories(home.resolve("sys").resolve("devices"));
        ModelServer.SYS_CPU = devices;
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        ModelServer.os = ModelServer.Os.linux;
        ModelServer.runner = cmd -> {
            ran.add(cmd);
            if (cmd.get(0).equals("lscpu")) { if (noLscpu) throw new IOException("Cannot run program \"lscpu\": error=2, No such file or directory"); return new ModelServer.Result(0, lscpu); }
            return new ModelServer.Result(0, "");
        };
    }

    @AfterEach void restore() {
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.SYS_CPU = realSysCpu;
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** The kernel's lists of a hybrid processor's cores, by kind ("cpu_core", "cpu_atom", "cpu_lowpower" → "0-5"). */
    void kinds(String... kindAndList) throws IOException {
        for (int i = 0; i < kindAndList.length; i += 2) {
            Path f = devices.resolve(kindAndList[i]).resolve("cpus");
            Files.createDirectories(f.getParent());
            Files.writeString(f, kindAndList[i + 1] + "\n");
        }
    }

    /** lscpu -p=CPU,CORE,MAXMHZ as the measured processor prints it: one logical CPU a core, 0-5 at 5.1 GHz, 6-13 at 4.4, 14-15 at 2.5. */
    static String measured() {
        StringBuilder b = new StringBuilder("# The following is the parsable format, which can be fed to other\n# programs.\n# CPU,Core,Maxmhz\n");
        for (int cpu = 0; cpu < 16; cpu++) b.append(cpu).append(',').append(cpu).append(',').append(cpu < 6 ? "5100.0000" : cpu < 14 ? "4400.0000" : "2500.0000").append('\n');
        return b.toString();
    }

    /** The earlier laptop: six performance cores with two threads each (CPUs 0-11) at 5.2 GHz, eight efficiency cores (CPUs 12-19) at 4.1. */
    static String laptop() {
        StringBuilder b = new StringBuilder("# CPU,Core,Maxmhz\n");
        for (int cpu = 0; cpu < 12; cpu++) b.append(cpu).append(',').append(cpu / 2).append(",5200.0000\n");
        for (int cpu = 12; cpu < 20; cpu++) b.append(cpu).append(',').append(cpu - 6).append(",4100.0000\n");
        return b.toString();
    }

    static List<Integer> upTo(int n) { return IntStream.range(0, n).boxed().toList(); }

    @Test
    void theMeasuredProcessorRunsOnItsSixPerformanceCores() throws Exception {
        lscpu = measured();
        kinds("cpu_core", "0-5", "cpu_atom", "6-13", "cpu_lowpower", "14-15");
        assertEquals(upTo(6), ModelServer.fastCores(), "the kernel's performance cores");
        assertEquals(upTo(14), ModelServer.byFrequency(ModelServer.coreMap(), 0.85), "the rule of before took fourteen: the fault as measured");
        // the model's start script: the container on those cores, and llama.cpp's threads as many
        ModelServer.Row row = ModelServer.baseRow("qwen3.6-35b-a3b");
        var p = ModelServer.plan(ModelServer.Os.linux, row, home.resolve("models").resolve(row.file()), home.resolve("model"), home.resolve("u"), "all", 10, false, null, "cuda", null, null, false, "--cpu-moe --no-mmproj-offload");
        assertTrue(p.runScript().contains(" --cpuset-cpus=0,1,2,3,4,5 ") && p.runScript().contains(" --cpu-moe --no-mmproj-offload -t 6 -tb 6 "), p.runScript());
        // the same processor on a kernel that lists no kinds: by top frequency, 4.4 GHz is 86 % of 5.1, under the 90 % a fast core needs now
        Files.delete(devices.resolve("cpu_core").resolve("cpus"));
        assertEquals(upTo(6), ModelServer.fastCores());
        // a list the kernel wrote in a form this program does not read is no list: top frequency decides
        kinds("cpu_core", "performance cores");
        assertEquals(upTo(6), ModelServer.fastCores());
    }

    @Test
    void theKernelsListDecidesWhereTopFrequencyCannotTell() throws Exception {
        // four performance cores at 5.0 GHz, four efficiency cores at 4.7 (94 %): by top frequency every core would count
        StringBuilder b = new StringBuilder();
        for (int cpu = 0; cpu < 8; cpu++) b.append(cpu).append(',').append(cpu).append(cpu < 4 ? ",5000.0000\n" : ",4700.0000\n");
        lscpu = b.toString();
        assertEquals(upTo(8), ModelServer.fastCores(), "with no list from the kernel: by frequency");
        kinds("cpu_core", "0-3", "cpu_atom", "4-7");
        assertEquals(upTo(4), ModelServer.fastCores(), "the kernel's list of performance cores");
        // a list that names no core lscpu maps is no help: by frequency
        kinds("cpu_core", "40-43");
        assertEquals(upTo(8), ModelServer.fastCores());
    }

    @Test
    void aProcessorOfOneKindRunsOnEveryCore() throws Exception {
        // eight cores with two threads each, all at 4.5 GHz; the kernel lists no kinds
        StringBuilder b = new StringBuilder();
        for (int cpu = 0; cpu < 16; cpu++) b.append(cpu).append(',').append(cpu % 8).append(",4500.0000\n");
        lscpu = b.toString();
        assertEquals(upTo(8), ModelServer.fastCores(), "one logical CPU for each of the eight cores");
        // cores of one kind whose top frequencies differ a little (the fastest few boost higher): every one counts
        b = new StringBuilder();
        for (int cpu = 0; cpu < 8; cpu++) b.append(cpu).append(',').append(cpu).append(cpu < 2 ? ",5700.0000\n" : ",5250.0000\n");
        lscpu = b.toString();
        assertEquals(upTo(8), ModelServer.fastCores(), "5.25 GHz is 92 % of 5.7");
        // lscpu gives no frequency at all: every core
        lscpu = "0,0,\n1,1,\n2,2,\n3,3,\n";
        assertEquals(upTo(4), ModelServer.fastCores());
    }

    @Test
    void theEarlierLaptopRunsOnItsSixPerformanceCoresOneThreadEach() throws Exception {
        lscpu = laptop();
        kinds("cpu_core", "0-11", "cpu_atom", "12-19");
        assertEquals(List.of(0, 2, 4, 6, 8, 10), ModelServer.fastCores(), "the kernel lists both threads of each performance core; one is taken for each core");
        Files.delete(devices.resolve("cpu_core").resolve("cpus"));
        assertEquals(List.of(0, 2, 4, 6, 8, 10), ModelServer.fastCores(), "and by top frequency, as before: 4.1 GHz is 79 % of 5.2");
    }

    @Test
    void withoutLscpuNoCoresAreChosenAndTheScriptIsAsItWas() throws Exception {
        noLscpu = true;
        kinds("cpu_core", "0-5", "cpu_atom", "6-13");
        assertEquals(List.of(), ModelServer.fastCores(), "the kernel's list alone does not say which logical CPUs share a core");
        ModelServer.Row row = ModelServer.baseRow("qwen3.6-35b-a3b");
        var p = ModelServer.plan(ModelServer.Os.linux, row, home.resolve("models").resolve(row.file()), home.resolve("model"), home.resolve("u"), "all", 10, false, null, "cuda", null, null, false, "--cpu-moe --no-mmproj-offload");
        assertFalse(p.runScript().contains("--cpuset-cpus") || p.runScript().contains(" -t "), "llama.cpp chooses its threads itself, as it always did then: " + p.runScript());
    }

    @Test
    void macOsAsksForItsPerformanceCoresAndWindowsCountsEveryCore() {
        ModelServer.os = ModelServer.Os.macos;
        ModelServer.runner = cmd -> { ran.add(cmd); return new ModelServer.Result(0, "6\n"); };
        assertEquals(upTo(6), ModelServer.fastCores());
        assertTrue(String.join(" ", ran.get(ran.size() - 1)).contains("sysctl -n hw.perflevel0.physicalcpu"), ran.toString());
        ModelServer.os = ModelServer.Os.windows;
        ModelServer.runner = cmd -> { ran.add(cmd); return new ModelServer.Result(0, "16\n"); };
        assertEquals(upTo(16), ModelServer.fastCores(), "NumberOfCores counts the cores of every kind: Windows is not told them apart");
    }

    // ---- an install made before ----

    /** The model with its experts in RAM, installed by a release before this one on the measured processor: on fourteen cores. Its start script. */
    Path installedBefore() throws Exception {
        lscpu = measured();
        kinds("cpu_core", "0-5", "cpu_atom", "6-13", "cpu_lowpower", "14-15");
        Path dir = Files.createDirectories(ModelServer.dir());
        ModelServer.Row row = ModelServer.baseRow("qwen3.6-35b-a3b");
        Path file = home.resolve("models").resolve(row.file());
        var p = ModelServer.plan(ModelServer.Os.linux, row, file, dir, ModelServer.unitPath(ModelServer.Os.linux), "all", 10, false, "89-1.8", "cuda", null, null, false, "--cpu-moe --no-mmproj-offload");
        ModelServer.writeFiles(dir, ModelServer.filesOf(p));
        Files.writeString(dir.resolve("run.sh"), p.runScript().replace("--cpuset-cpus=0,1,2,3,4,5 ", "--cpuset-cpus=0,1,2,3,4,5,6,7,8,9,10,11,12,13 ").replace(" -t 6 -tb 6 ", " -t 14 -tb 14 "));
        Files.createDirectories(p.unit().getParent()); Files.writeString(p.unit(), p.unitText());
        Files.writeString(dir.resolve("plan.properties"), ModelServer.planProperties(row, file, "all", 10, false) + "chosen=suggested\n" + ModelServer.sizeLines("--cpu-moe --no-mmproj-offload"));
        ModelServer.recordGuard(dir, "no-room", "");
        Files.writeString(dir.resolve("previous"), "\n\n\n");
        return dir;
    }

    @Test
    void anUpgradeMovesAnInstallFromBeforeToTheseCoresOnceAndSaysSo() throws Exception {
        Path dir = installedBefore();
        String before = Files.readString(dir.resolve("run.sh"));
        var out = new ByteArrayOutputStream();
        assertEquals("qwen3.6-35b-a3b", ModelServer.upgrade(new PrintStream(out, true, StandardCharsets.UTF_8), true, false));
        assertEquals("  The model server of this machine now gives qwen3.6-35b-a3b the processor's 6 fast cores, where an earlier version gave it 14: "
                + "on a processor with fast and slow cores, the slow ones hold back how fast the model writes.\n", out.toString(StandardCharsets.UTF_8));
        assertEquals(before.replace("--cpuset-cpus=0,1,2,3,4,5,6,7,8,9,10,11,12,13 ", "--cpuset-cpus=0,1,2,3,4,5 ").replace(" -t 14 -tb 14 ", " -t 6 -tb 6 "), Files.readString(dir.resolve("run.sh")), "the cores and the threads, and nothing else");
        assertTrue(ran.contains(List.of("systemctl", "--user", "restart", ModelServer.UNIT)), "the proxy started again, so that a model loaded on the old cores is let go: " + ran);
        // once: the next start of the service finds nothing to do
        ran.clear(); out.reset();
        assertEquals("", ModelServer.upgrade(new PrintStream(out, true, StandardCharsets.UTF_8), true, false));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertFalse(ran.stream().anyMatch(c -> c.contains("restart")), ran.toString());
    }

    @Test
    void coresWrittenByHandAnotherProgramsScriptOrNoCoresReadNowAreLeftAsTheyAre() throws Exception {
        Path dir = installedBefore();
        String before = Files.readString(dir.resolve("run.sh"));
        var out = new PrintStream(new ByteArrayOutputStream(), true);
        // threads that are not as many as the cores: written by hand
        String byHand = before.replace(" -t 14 -tb 14 ", " -t 4 -tb 4 ");
        Files.writeString(dir.resolve("run.sh"), byHand);
        assertFalse(ModelServer.coresRule(dir, out));
        assertEquals(byHand, Files.readString(dir.resolve("run.sh")));
        // a range, which this program never writes
        byHand = before.replace("--cpuset-cpus=0,1,2,3,4,5,6,7,8,9,10,11,12,13 ", "--cpuset-cpus=0-13 ");
        Files.writeString(dir.resolve("run.sh"), byHand);
        assertFalse(ModelServer.coresRule(dir, out));
        assertEquals(byHand, Files.readString(dir.resolve("run.sh")));
        // another program's model server in this folder
        String theirs = before.replace("--name " + ModelServer.CONTAINER + " ", "--name other-model ");
        Files.writeString(dir.resolve("run.sh"), theirs);
        assertFalse(ModelServer.coresRule(dir, out));
        assertEquals(theirs, Files.readString(dir.resolve("run.sh")));
        // no cores can be read now: what the install chose stays
        Files.writeString(dir.resolve("run.sh"), before);
        noLscpu = true;
        assertFalse(ModelServer.coresRule(dir, out));
        assertEquals(before, Files.readString(dir.resolve("run.sh")));
        // and a model server that is not in a container (macOS, Windows) has no start script of this kind
        noLscpu = false;
        ModelServer.os = ModelServer.Os.windows;
        assertFalse(ModelServer.coresRule(dir, out));
        assertEquals(before, Files.readString(dir.resolve("run.sh")));
    }
}
