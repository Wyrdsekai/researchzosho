package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import java.util.function.IntPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where nothing proves the way out (macOS and Windows, whose model server is a plain program, and a Linux install set up able to reach the
 * network from the start), the install asks the model for a first answer all the same, and one that does not answer is a failed install:
 * the reason read from the model's program and said, nothing left running or set to start, the library's settings as they were, exit 1.
 * Until 2026-12-04 nothing asked there, and "Done." was said of a model that could not load. A stand-in answers for the machine and the model.
 */
class ModelServerFirstAnswerTest {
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

    @TempDir Path home;

    /** The machine: its system, its NVIDIA card (0 for none), its RAM; what the model answers; what its program says when it is started once. */
    ModelServer.Os os = ModelServer.Os.linux;
    int cardMiB = 16_380;
    long ramGb = 16;
    boolean started;
    final List<List<String>> ran = new ArrayList<>();
    final List<String> asked = new ArrayList<>();
    final Map<String, String> networks = new HashMap<>();
    List<String> refused = List.of();
    String modelSays = "", startSays = "";
    int startCode = 1;

    boolean serverStart(List<String> cmd) { return cmd.get(0).endsWith("run.sh") || cmd.get(0).endsWith("llama-server") || cmd.get(0).endsWith("llama-server.exe"); }

    ModelServer.Result run(List<String> cmd) {
        ran.add(cmd);
        String c = cmd.get(0), all = String.join(" ", cmd);
        if (serverStart(cmd)) return new ModelServer.Result(startCode, startSays);
        if (c.equals("ip")) {
            StringBuilder b = new StringBuilder("default via 192.168.1.1 dev eth0 proto dhcp src 192.168.1.20 metric 100\n192.168.1.0/24 dev eth0 proto kernel scope link src 192.168.1.20\n");
            networks.forEach((n, net) -> b.append(net.split(" ")[1]).append(" dev br-6bd65cf20e25 proto kernel scope link src 172.16.211.1 linkdown\n"));
            return new ModelServer.Result(0, b.toString());
        }
        if (all.contains("MemTotal") || all.contains("hw.memsize") || all.contains("TotalPhysicalMemory")) return new ModelServer.Result(0, ramGb * 1073741824L + "\n");
        if (all.contains("NumberOfCores") || all.contains("physicalcpu")) return new ModelServer.Result(0, "8\n");
        if (c.equals("nvidia-smi")) {
            if (cardMiB == 0) return new ModelServer.Result(127, "nvidia-smi: not found");
            return new ModelServer.Result(0, all.contains("compute_cap") ? "8.9\n" : all.contains("name,") ? "NVIDIA RTX A4000, " + cardMiB + "\n" : cardMiB + "\n");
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
        if (c.equals("loginctl")) return new ModelServer.Result(0, cmd.get(1).equals("show-user") ? "yes\n" : "");
        if (c.equals("systemctl") || c.equals("launchctl") || c.equals("schtasks")) {
            if (cmd.contains("enable") || cmd.contains("restart") || cmd.contains("bootstrap")) started = true;
            if (cmd.contains("disable") || cmd.contains("bootout") || cmd.contains("/delete")) started = false;
            return new ModelServer.Result(0, cmd.contains("is-active") ? "active\n" : "");
        }
        if (!c.equals("docker")) return new ModelServer.Result(0, "");
        String verb = cmd.get(1);
        if (verb.equals("info")) return new ModelServer.Result(0, "map[nvidia:{...} runc:{...}]");
        if (verb.equals("network")) {
            String op = cmd.get(2);
            if (op.equals("inspect")) { String have = networks.get(cmd.get(3)); return have == null ? new ModelServer.Result(1, "not found\n") : new ModelServer.Result(0, (all.contains(".IPAM") ? have : have.split(" ")[0]) + "\n"); }
            if (op.equals("create")) {
                String subnet = cmd.get(cmd.indexOf("--subnet") + 1);
                if (refused.contains(subnet)) return new ModelServer.Result(1, "Error response from daemon: invalid pool request: Pool overlaps with other one on this address space\n");
                networks.put(cmd.get(cmd.size() - 1), "true " + subnet); return new ModelServer.Result(0, "6bd65cf20e25\n");
            }
            if (op.equals("rm")) return new ModelServer.Result(networks.remove(cmd.get(3)) != null ? 0 : 1, "");
        }
        if (verb.equals("image")) return new ModelServer.Result(0, "sha256:abc\n");
        if (verb.equals("run") && cmd.contains("--entrypoint")) return new ModelServer.Result(0, "13.33.109.46");
        if (verb.equals("exec") && cmd.contains("curl")) return new ModelServer.Result(7, "curl: (7) Failed to connect\n");
        if (verb.equals("exec") && cmd.contains("getent")) return new ModelServer.Result(2, "");
        return new ModelServer.Result(0, "");
    }

    @BeforeEach void standIn() throws Exception {
        Path sys = Files.createTempDirectory(home, "sys");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        GuardFound.forget();
        ModelServer.SECOND_MS = 10;
        ModelServer.runner = this::run;
        ModelServer.detach = cmd -> { ran.add(cmd); if (cmd.contains("-File")) started = true; };
        ModelServer.downloader = (url, dest) -> { Files.createDirectories(dest.getParent()); Files.writeString(dest, "x"); ModelServerTest.standsFor(dest); };
        ModelServer.health = base -> started;
        ModelServer.loaded = base -> {
            try { return "{\"running\":[{\"model\":\"" + ModelServer.readPlan(ModelServer.dir()).getOrDefault("name", "?") + "\",\"state\":\"ready\"},{\"model\":\"guard\",\"state\":\"ready\"}]}"; } catch (IOException e) { return ""; }
        };
        ModelServer.asker = new ModelServer.Asker() {
            @Override public String complete(String base, String model, int seconds) { asked.add("complete " + model + " " + seconds); return modelSays; }
            @Override public String embed(String base, int seconds) { asked.add("embed"); return ""; }
            @Override public void rest(String base) { asked.add("rest"); }
            @Override public String guard(String base, int seconds) { asked.add("guard"); return ""; }
        };
    }

    @AfterEach void restore() {
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.downloader = realDownloader; ModelServer.detach = realDetach;
        ModelServer.health = realHealth; ModelServer.asker = realAsker; ModelServer.loaded = realLoaded;
        ModelServer.sums.clear(); ModelServer.sums.putAll(realSums); ModelServer.sizes.clear(); ModelServer.sizes.putAll(realSizes);
        ModelServer.SECOND_MS = 1000;
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        System.setProperty("user.home", realHome);
        Config.invalidate();
        GuardFound.forget();
    }

    /** `model install` as the command runs it: its exit code, and what it printed with the scratch home written /home/user. */
    record Done(int code, String said) { }

    Done install() {
        ModelServer.os = os;
        var out = new ByteArrayOutputStream();
        int code = ModelServer.command(new String[]{"model", "install", "--own"}, 1, new PrintStream(out, true, StandardCharsets.UTF_8));
        return new Done(code, out.toString(StandardCharsets.UTF_8).replace(home.toString(), "/home/user"));
    }

    /**
     * Pinned before the change (2026-12-04): a Linux install that is set up able to reach the network because the setting asks for it, on a
     * 16 GB card with 16 GB of RAM (gpt-oss-20b, the embeddings server beside it, no room for the guard), says this when its model works.
     * The change added the one line before "Done." and nothing else.
     */
    static final String OPEN_SAID = """
              Downloading the model gpt-oss-20b-F16.gguf (about 14 GB) into /home/user/models. This is a large file and can take a while; it is checked when it is done.
              Fetching llama-swap 255, the small program that starts the model when something needs it and stops it when nothing does.
              There is no room on the card beside the model for the guard model (it needs about 2.3 GB), so it is not added. Without it the model checks each page a research run fetches alone, as before.
              Downloading the embeddings model (Qwen/Qwen3-Embedding-0.6B, about 1.2 GB) into /home/user/.researchzosho/embed/Qwen3-Embedding-0.6B-97b0c61. It is checked when it is done.
              The setting model_network is open, so the model server is set up able to reach the network, as earlier versions did.
              Asking the model for a first answer, to see that it works. The model is loaded for this, which can take a few minutes with a large one.
              Done. The model starts by itself at http://127.0.0.1:8211 when the library needs it (it runs on CUDA in Docker), and stops again after 10 minutes with nothing to do, so it only uses the machine while it works. The library is set to use it.
              The embeddings server (Qwen/Qwen3-Embedding-0.6B) comes up at the same address beside it and stays; search by meaning is on. `researchzosho rebuild` indexes what is already on the shelves with it.
              The library now uses the model gpt-oss-20b at http://127.0.0.1:8211. To see how it is doing: researchzosho model status
            """;

    static final String ASKING = "  Asking the model for a first answer, to see that it works. The model is loaded for this, which can take a few minutes with a large one.\n";
    static final String PREMATURE = "!it returned HTTP 502: upstream command exited prematurely";

    @Test
    void pinAWorkingOpenLinuxInstallSaysWhatItSaid() throws Exception {
        Config.set(ModelServer.MODEL_NETWORK, "open");
        Done d = install();
        assertEquals(0, d.code(), d.said());
        assertEquals(OPEN_SAID, d.said());
        assertEquals(List.of("complete gpt-oss-20b 660", "rest"), asked, "one request, and the card let go after it");
        assertTrue(ran.stream().noneMatch(this::serverStart), "the model's program is not started by the installer when it answers: " + ran);
    }

    /** A working install on each system: the one request is all it pays, said before it is made, and the model is let go after it. */
    @Test
    void aWorkingInstallAsksOnceOnEachSystem() throws Exception {
        // a Linux install that could not be set up with no way out (Docker refused every range): open from the start, and asked the same way
        refused = ModelServer.RANGES;
        Done d = install();
        assertEquals(0, d.code(), d.said());
        assertTrue(d.said().contains("because Docker did not make its network (Error response from daemon: invalid pool request: Pool overlaps with other one on this address space). It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install\n"
                + ASKING + "  Done. "), d.said());
        assertEquals(List.of("complete gpt-oss-20b 660", "rest"), asked);
        // a Mac of 13 GB: the 9B, no room for the guard
        tidy(); os = ModelServer.Os.macos; cardMiB = 0; ramGb = 13;
        d = install();
        assertEquals(0, d.code(), d.said());
        assertTrue(d.said().contains("in its version for Metal.\n") && d.said().contains(ASKING + "  Done. The model starts by itself at http://127.0.0.1:8211 when the library needs it (it runs on Metal)"), d.said());
        assertEquals(List.of("complete qwen3.5-9b 660", "rest"), asked);
        assertTrue(ran.stream().noneMatch(this::serverStart), ran.toString());
        assertEquals("http://127.0.0.1:8211", Config.get("RESEARCHZOSHO_DRIVE"));
    }

    @Test
    void aWorkingInstallOnWindowsAsksOnce() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.arch", "").contains("64") && !System.getProperty("os.arch", "").contains("aarch"), "the Windows path is x64");
        os = ModelServer.Os.windows; cardMiB = 0; ramGb = 13;
        Done d = install();
        assertEquals(0, d.code(), d.said());
        assertTrue(d.said().contains(ASKING + "  Done. The model starts by itself at http://127.0.0.1:8211 when the library needs it (it runs on Vulkan)"), d.said());
        assertEquals(List.of("complete gemma-4-e4b 660", "rest"), asked);
        assertTrue(ran.stream().noneMatch(this::serverStart), ran.toString());
    }

    /** What an install that failed left, taken away as a person would before trying again; the counters cleared. */
    void tidy() throws IOException {
        Path dir = ModelServer.dir();
        if (Files.isDirectory(dir)) try (var s = Files.walk(dir)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
        started = false; ran.clear(); asked.clear(); networks.clear();
    }

    /**
     * An install whose model does not answer, on the system the machine is: exit 1, the sentence with the reason, nothing left running or set
     * to start, the library's settings as they were (a drive the person had set), the program's words kept, and its program started once by
     * the installer with the proxy taken out first. The sentence's reason, with what follows it.
     */
    String fails(String programSays, int code) throws Exception {
        tidy();
        Config.set("RESEARCHZOSHO_DRIVE", "http://elsewhere.example:8080");
        modelSays = PREMATURE; startSays = programSays; startCode = code;
        Done d = install();
        assertEquals(1, d.code(), d.said());
        String said = d.said();
        assertTrue(said.contains(ASKING), said);
        for (String no : List.of("Done.", "The library now uses", "The library is set to use it", "search by meaning is on")) assertFalse(said.contains(no), no + ": " + said);
        assertEquals("http://elsewhere.example:8080", Config.stored("RESEARCHZOSHO_DRIVE"), "the library's settings as they were");
        assertFalse(started, "the proxy is not running");
        Path dir = ModelServer.dir();
        assertFalse(Files.exists(ModelServer.unitPath(os)), "nothing set to start: " + ModelServer.unitPath(os));
        assertFalse(Files.exists(dir.resolve("config.yaml")) || Files.exists(dir.resolve("plan.properties")));
        assertEquals(programSays, Files.readString(dir.resolve(ModelServer.START_LOG)), "what the model's program said, kept");
        assertTrue(Files.isRegularFile(dir.resolve(ModelServer.LAST_TRY)));
        int out = -1, once = -1;
        for (int i = 0; i < ran.size(); i++) {
            List<String> c = ran.get(i);
            if (c.contains("disable") || c.contains("bootout") || c.contains("/delete")) out = i;
            if (serverStart(c)) { assertEquals(-1, once, "started once: " + ran); once = i; }
        }
        assertTrue(once > out && out >= 0, "the proxy's service is taken out before the model's program is started once: " + ran);
        String head = "  The model could not be set up: it did not start, because ";
        assertTrue(said.contains(head), said);
        String rest = said.substring(said.indexOf(head) + head.length());
        assertTrue(rest.contains(". Nothing of the model server is left running or set to start, and the library's settings are as they were. The model files in /home/user/models stay, so another try does not download them again. "), rest);
        return rest.strip();
    }

    @Test
    void onAMacAModelThatDoesNotAnswerIsAFailedInstallAndItsReasonIsSaid() throws Exception {
        os = ModelServer.Os.macos; cardMiB = 0; ramGb = 13;
        // in the form llama.cpp's Metal build writes these (not a log kept from a Mac: none was run here)
        assertEquals("it does not fit in the memory this Mac lets its graphics use (about 9 GB), and the model's program ran out of it while it started (error: failed to allocate buffer, size = 6144.00 MiB). "
                + "Nothing of the model server is left running or set to start, and the library's settings are as they were. The model files in /home/user/models stay, so another try does not download them again. "
                + "To try again when more of the memory is free: researchzosho model install. To use a model that runs on another machine instead: researchzosho model use <its address>",
                fails("ggml_metal_init: picking default device\nggml_backend_metal_buffer_type_alloc_buffer: error: failed to allocate buffer, size = 6144.00 MiB\nllama_model_load: error loading model\n", 1));
        // its program was started by the command its config holds, on the port the proxy gives first, the template's words unquoted as a shell would
        List<String> once = ran.stream().filter(this::serverStart).findFirst().orElseThrow();
        Path dir = ModelServer.dir();
        assertEquals(dir.resolve("llama").resolve("llama-server").toString(), once.get(0));
        assertEquals("10001", once.get(once.indexOf("--port") + 1));
        assertEquals(home.resolve("models").resolve("Qwen3.5-9B-Q4_K_M.gguf").toString(), once.get(once.indexOf("-m") + 1));
        assertEquals("{\"enable_thinking\":false}", once.get(once.indexOf("--chat-template-kwargs") + 1), once.toString());
        assertTrue(fails("gguf_init_from_file: failed to open GGUF file '" + home.resolve("models/Qwen3.5-9B-Q4_K_M.gguf") + "' (No such file or directory)\n", 1)
                .startsWith("the model's program could not read the model file (failed to open GGUF file '/home/user/models/Qwen3.5-9B-Q4_K_M.gguf' (No such file or directory)). It may have been moved, deleted or not fully downloaded."));
        assertTrue(fails("main: something went its own way\nmain: exiting\n", 1)
                .startsWith("of something this program does not recognise: the last thing the model's program said was \"main: exiting\", and all it said is in /home/user/.researchzosho/model/model-start.log."));
        assertTrue(fails("", -1).startsWith("it did not answer when it was asked (it returned HTTP 502: upstream command exited prematurely), and started once more by itself it was still loading after 120 seconds: it may only be slow to load."));
        assertTrue(fails("", 1).startsWith("it did not answer when it was asked (it returned HTTP 502: upstream command exited prematurely), and started once more by itself it stopped without a word."));
    }

    /**
     * Seen on a Mac on 2026-12-05, with a model file that could not load: the one start came 32 ms after the proxy was taken out, on the
     * port the proxy gives first, which a server the proxy had started still held. It said "couldn't bind HTTP server socket", and the
     * install said it did not recognise the reason. The one start waits until those ports are let go, ten seconds at most, and listens
     * on a port nothing holds.
     */
    @Test
    void theOneStartWaitsForTheServersTheProxyHadStartedAndListensOnAPortNothingHolds() throws Exception {
        os = ModelServer.Os.macos; cardMiB = 0; ramGb = 13;
        IntPredicate listensWas = ModelServer.listens;
        IntSupplier portWas = ModelServer.oncePort;
        long secondWas = ModelServer.SECOND_MS;
        List<Integer> looked = new ArrayList<>();
        int[] held = {3};   // the proxy's first port is held for three looks more
        ModelServer.listens = port -> { looked.add(port); return port == 10001 && held[0]-- > 0; };
        ModelServer.oncePort = () -> 43210;
        ModelServer.SECOND_MS = 0;
        try {
            // the model's program's own lines, as that Mac's wrote them of a file cut short: the time first, then the mark of the level
            String said = fails("0.00.068.467 E llama_model_load: error loading model: tensor 'token_embd.weight' data is not within the file bounds, model is corrupted or incomplete\n"
                    + "0.00.087.573 E cmn  common_init_: failed to load model '/home/user/models/cut-short.gguf'\n0.00.087.721 E srv  llama_server: exiting due to model loading error\n", 1);
            assertTrue(said.startsWith("the model's program could not read the model file (error loading model: tensor 'token_embd.weight' data is not within the file bounds, model is corrupted or incomplete). "
                    + "It may have been moved, deleted or not fully downloaded."), said);
            List<String> once = ran.stream().filter(this::serverStart).findFirst().orElseThrow();
            assertEquals("43210", once.get(once.indexOf("--port") + 1), "a port nothing holds, not the one the proxy gives first");
            assertEquals(List.of(10001, 10001, 10001, 10001, 10002, 10003), looked, "the proxy's ports looked at until its servers had let go of them, and only then the start");
            // a port that is never let go does not hold the install up for ever: it is started all the same, on its own port
            looked.clear(); ran.clear();
            ModelServer.listens = port -> { looked.add(port); return true; };
            assertTrue(fails("gguf_init_from_file: failed to read tensor data\n", 1).startsWith("the model's program could not read the model file"));
            assertEquals(ModelServer.LETTING_GO_LOOKS, looked.size(), "looked at a bounded number of times");
            assertTrue(ran.stream().anyMatch(this::serverStart), "and started");
        } finally { ModelServer.listens = listensWas; ModelServer.oncePort = portWas; ModelServer.SECOND_MS = secondWas; }
    }

    @Test
    void onWindowsAModelThatDoesNotAnswerIsAFailedInstallAndItsReasonIsSaid() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.arch", "").contains("64") && !System.getProperty("os.arch", "").contains("aarch"), "the Windows path is x64");
        os = ModelServer.Os.windows; cardMiB = 0; ramGb = 16;   // half of it, 8 GB: the 9B
        // in the form llama.cpp's Vulkan build writes these (as the reasons' own test has them; not a log kept from a Windows run)
        assertTrue(fails("ggml_vulkan: Device memory allocation of size 1411383296 failed.\nggml_vulkan: Requested buffer size exceeds device memory allocation limit: ErrorOutOfDeviceMemory\n", 1)
                .startsWith("it does not fit in the graphics card's memory: the card has about 8 GB for it, and the model's program ran out of it while it started (Requested buffer size exceeds device memory allocation limit: ErrorOutOfDeviceMemory)."));
        // started by its config's command as Windows hands it on: the JVM quotes a word with a space, the C runtime splits the line again
        List<String> once = ran.stream().filter(this::serverStart).findFirst().orElseThrow();
        List<String> got = ServiceWindowsPathTest.argv(ServiceWindowsPathTest.commandLine(once));
        assertEquals(ModelServer.dir().resolve("llama").resolve("llama-server.exe").toString(), got.get(0));
        assertEquals("10001", got.get(got.indexOf("--port") + 1));
        assertEquals("{\"enable_thinking\":false}", got.get(got.indexOf("--chat-template-kwargs") + 1), "the template's words reach the program as the proxy hands them on: " + once);
        assertTrue(fails("ggml_vulkan: No devices found.\n", 1).startsWith("the model's program found no graphics card it can use (No devices found.): the card's driver is not working. "
                + "Nothing of the model server is left running or set to start"));
        assertTrue(fails("gguf_init_from_file: failed to open GGUF file 'C:\\Users\\user\\models\\Qwen3.5-9B-Q4_K_M.gguf'\n", 1).startsWith("the model's program could not read the model file"));
        assertTrue(fails("main: exiting\n", 1).startsWith("of something this program does not recognise: the last thing the model's program said was \"main: exiting\""));
    }

    @Test
    void onAnOpenLinuxInstallAModelThatDoesNotAnswerIsAFailedInstallAndItsReasonIsSaid() throws Exception {
        Config.set(ModelServer.MODEL_NETWORK, "open");
        assertTrue(fails("E ggml_backend_cuda_buffer_type_alloc_buffer: allocating 1346.03 MiB on device 0: cudaMalloc failed: out of memory\nE srv  server_run_i: exiting due to model loading error\n", 1)
                .startsWith("it does not fit in the graphics card's memory: the card has 16 GB, 16.0 GB of it free now, and the model's program ran out of it while it started (allocating 1346.03 MiB on device 0: cudaMalloc failed: out of memory)."));
        assertTrue(ran.stream().anyMatch(c -> c.get(0).endsWith("run.sh") && c.size() == 2 && c.get(1).isEmpty()), "its own start script, on a port Docker picks: " + ran);
        assertTrue(ran.contains(List.of("docker", "stop", ModelServer.CONTAINER)), "and its container stopped: " + ran);
        assertTrue(fails("docker: Error response from daemon: could not select device driver \"\" with capabilities: [[gpu]].\n", 125)
                .startsWith("the model's program could not use the graphics card from inside its container (Error response from daemon: could not select device driver \"\" with capabilities: [[gpu]].), so Docker does not pass the card to it"));
        assertTrue(fails("E gguf_init_from_file: failed to open GGUF file '/m/gpt-oss-20b-F16.gguf' (No such file or directory)\n", 1).startsWith("the model's program could not read the model file"));
        assertTrue(fails("E main: exiting\n", 1).startsWith("of something this program does not recognise"));
        // and the same where Docker refused every range, so that the install was open from the start
        Config.set(ModelServer.MODEL_NETWORK, "");
        refused = ModelServer.RANGES;
        String r = fails("E main: exiting\n", 1);
        assertTrue(r.startsWith("of something this program does not recognise"), r);
    }
}
