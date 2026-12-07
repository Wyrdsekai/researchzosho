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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The card `model install --gpu <index>` names is the one whose memory the model is sized by (2026-12-04: the free memory was read from the
 * first card nvidia-smi lists, whatever card `--gpu` named, so `--gpu 2` sized the model by card 0). A stand-in Linux machine with three
 * NVIDIA cards, each with its own free memory, 16 GB of RAM (so the model with its experts in RAM is not offered) and a card Text Embeddings
 * Inference has a version for (the embeddings server goes beside the model, 1,331 MiB). With no card named, the reading is what it was.
 */
class ModelServerCardTest {
    final ModelServer.Os realOs = ModelServer.os;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final ModelServer.Downloader realDownloader = ModelServer.downloader;
    final Predicate<String> realHealth = ModelServer.health;
    final ModelServer.Asker realAsker = ModelServer.asker;
    final Function<String, String> realLoaded = ModelServer.loaded;
    final Function<String, ModelServer.Served> realServedAt = ModelServer.servedAt;
    final Map<String, String> realSums = new HashMap<>(ModelServer.sums);
    final Map<String, Long> realSizes = new HashMap<>(ModelServer.sizes);
    final String realHome = System.getProperty("user.home");
    final Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;

    @TempDir Path home;

    /** A card as nvidia-smi lists it: index, identifier, whole memory and free memory in MiB. */
    record Card(int index, String uuid, int totalMiB, int freeMiB) { }

    /** Card 0 is small and nearly full, card 1 is large and empty, card 2 is in between: the first card is not the one asked for. */
    final List<Card> cards = new ArrayList<>(List.of(
            new Card(0, "GPU-0a1b2c3d-0000-4000-8000-000000000000", 8_188, 8_000),
            new Card(1, "GPU-1b2c3d4e-1111-4111-8111-111111111111", 49_140, 47_000),
            new Card(2, "GPU-2c3d4e5f-2222-4222-8222-222222222222", 24_564, 24_000)));
    /** This program's own containers' processes: container → {pid, card index, MiB}; and another program's process on card 0. */
    final Map<String, long[]> own = new LinkedHashMap<>();
    final List<List<String>> ran = new ArrayList<>();
    final Map<String, String> networks = new HashMap<>();
    boolean started;
    String modelSays = "", startSays = "";

    ModelServer.Result run(List<String> cmd) {
        ran.add(cmd);
        String c = cmd.get(0), all = String.join(" ", cmd);
        if (c.endsWith("run.sh")) return new ModelServer.Result(1, startSays);
        if (all.contains("MemTotal")) return new ModelServer.Result(0, 16L * 1073741824L + "\n");
        if (c.equals("nvidia-smi")) {
            String q = cmd.get(1);
            StringBuilder b = new StringBuilder();
            switch (q) {
                case "--query-gpu=name,memory.total" -> cards.forEach(k -> b.append("NVIDIA RTX A4000, ").append(k.totalMiB()).append('\n'));
                case "--query-gpu=memory.free" -> cards.forEach(k -> b.append(k.freeMiB()).append('\n'));
                case "--query-gpu=compute_cap" -> cards.forEach(k -> b.append("8.9\n"));
                case "--query-gpu=index,uuid,memory.total,memory.free,name" -> cards.forEach(k -> b.append(k.index()).append(", ").append(k.uuid()).append(", ").append(k.totalMiB()).append(", ").append(k.freeMiB()).append(", NVIDIA RTX A4000\n"));
                case "--query-compute-apps=pid,used_memory" -> { b.append("4242, 600\n"); own.values().forEach(p -> b.append(p[0]).append(", ").append(p[2]).append('\n')); }
                case "--query-compute-apps=gpu_uuid,pid,used_memory" -> { b.append(cards.get(0).uuid()).append(", 4242, 600\n"); own.values().forEach(p -> b.append(cards.get((int) p[1]).uuid()).append(", ").append(p[0]).append(", ").append(p[2]).append('\n')); }
                default -> { return new ModelServer.Result(2, "Field \"" + q + "\" is not a valid field to query.\n"); }
            }
            return new ModelServer.Result(0, b.toString());
        }
        if (c.equals("ip")) {
            StringBuilder b = new StringBuilder("default via 192.168.1.1 dev eth0 proto dhcp src 192.168.1.20 metric 100\n192.168.1.0/24 dev eth0 proto kernel scope link src 192.168.1.20\n");
            networks.forEach((n, net) -> b.append(net.split(" ")[1]).append(" dev br-6bd65cf20e25 proto kernel scope link src 172.16.211.1 linkdown\n"));
            return new ModelServer.Result(0, b.toString());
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
        if (verb.equals("inspect")) { long[] p = own.get(cmd.get(cmd.size() - 1)); return p == null ? new ModelServer.Result(1, "Error: No such object\n") : new ModelServer.Result(0, p[0] + "\n"); }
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
    }

    @BeforeEach void standIn() throws Exception {
        Path sys = Files.createTempDirectory(home, "sys");
        for (String d : List.of("drm", "kfd", "dev")) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        GuardFound.forget();
        ModelServer.SECOND_MS = 10;
        ModelServer.os = ModelServer.Os.linux;
        ModelServer.runner = this::run;
        ModelServer.downloader = (url, dest) -> { Files.createDirectories(dest.getParent()); Files.writeString(dest, "x"); ModelServerTest.standsFor(dest); };
        ModelServer.health = base -> started;
        ModelServer.loaded = base -> "";
        ModelServer.servedAt = base -> null;   // no other program's model server on this machine's usual ports (the real one would ask them)
        ModelServer.asker = new ModelServer.Asker() {
            @Override public String complete(String base, String model, int seconds) { return modelSays; }
            @Override public String embed(String base, int seconds) { return ""; }
            @Override public void rest(String base) { }
            @Override public String guard(String base, int seconds) { return "!no guard here"; }
        };
    }

    @AfterEach void restore() {
        ModelServer.os = realOs; ModelServer.runner = realRunner; ModelServer.downloader = realDownloader; ModelServer.health = realHealth; ModelServer.asker = realAsker; ModelServer.loaded = realLoaded; ModelServer.servedAt = realServedAt;
        ModelServer.sums.clear(); ModelServer.sums.putAll(realSums); ModelServer.sizes.clear(); ModelServer.sizes.putAll(realSizes);
        ModelServer.SECOND_MS = 1000;
        Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev;
        System.setProperty("user.home", realHome);
        Config.invalidate();
        GuardFound.forget();
    }

    String install(String gpus, ByteArrayOutputStream out) { return ModelServer.install(null, gpus, 10, false, new PrintStream(out, true, StandardCharsets.UTF_8)); }

    /**
     * Pinned before the change (2026-12-04): with no card named the free memory is the first card's, 8,000 MiB, with what this program's own
     * containers hold on any card counted as free, and the card's whole memory is the largest card's. 8,000 MiB holds Gemma 4 E4B with its
     * picture file, the embeddings server and the head room (3,884 + 1,136 + 1,331 + 1,024 = 7,375), and not the 9B (9,869).
     */
    @Test
    void withNoCardNamedTheFreeMemoryIsReadAsItWas() throws Exception {
        assertEquals(8_000, ModelServer.freeMiB(), 1e-9);
        assertEquals(49_140, ModelServer.cardMiB(), 1e-9);
        own.put(ModelServer.CONTAINER, new long[]{5151, 1, 20_000});
        assertEquals(28_000, ModelServer.freeMiB(), 1e-9, "this program's own model counted as free, whichever card it is on, as before");
        own.clear();
        var out = new ByteArrayOutputStream();
        assertEquals("gemma-4-e4b", install("all", out), out.toString());
        assertTrue(Files.readString(ModelServer.dir().resolve("run.sh")).contains("--gpus all "), Files.readString(ModelServer.dir().resolve("run.sh")));
        assertEquals("all", ModelServer.readPlan(ModelServer.dir()).get("gpus"));
    }

    /** The model server of a finished install taken out again, so that the next install starts from nothing. */
    void takeOut() {
        ModelServer.health = base -> false;
        assertFalse(ModelServer.uninstall(true).startsWith("!"));
        ModelServer.health = base -> started;
        ran.clear();
    }

    /**
     * Each card named in turn, by its index and by its identifier: its own free memory chooses. Card 1, 47,000 MiB free: the 27B at its
     * largest, 131072 tokens for four (25,170 + 1,331 + 1,024 = 27,525). Card 2, 24,000 free: the 27B for two (20,774 + 2,355 = 23,129; three
     * would need 25,327), said with card 2's numbers. Card 0, 8,000 free: Gemma 4 E4B, as with none named, since it is the first card.
     */
    @Test
    void theCardNamedIsTheOneTheModelIsSizedBy() throws Exception {
        assertEquals(8_000, ModelServer.freeMiB("0"), 1e-9);
        assertEquals(47_000, ModelServer.freeMiB("1"), 1e-9);
        assertEquals(24_000, ModelServer.freeMiB("2"), 1e-9);
        assertEquals(47_000, ModelServer.freeMiB(cards.get(1).uuid()), 1e-9, "by its identifier");
        assertEquals(47_000, ModelServer.freeMiB(cards.get(1).uuid().toLowerCase()), 1e-9, "in any case");
        assertEquals(24_564, ModelServer.cardMiB("2"), 1e-9, "the named card's whole memory, not the largest card's");
        assertEquals(24, ModelServer.budgetGb("2"), 1e-9);

        var out = new ByteArrayOutputStream();
        assertEquals("qwen3.8-27b", install("1", out), out.toString());
        String run = Files.readString(ModelServer.dir().resolve("run.sh"));
        assertTrue(run.contains("--gpus '\"device=1\"' ") && run.contains(" -c 131072 --parallel 4 "), run);
        assertEquals("1", ModelServer.readPlan(ModelServer.dir()).get("gpus"));
        assertFalse(out.toString().contains("The graphics card has"), "its largest setting: nothing to say of it: " + out);
        takeOut();

        out.reset();
        assertEquals("qwen3.8-27b", install("2", out), out.toString());
        run = Files.readString(ModelServer.dir().resolve("run.sh"));
        assertTrue(run.contains("--gpus '\"device=2\"' ") && run.contains(" -c 65536 --parallel 2 "), run);
        assertTrue(out.toString().startsWith("  The graphics card has 24 GB, 23.4 GB of it free, so the model qwen3.8-27b is set up for two requests at once instead of four.\n"), out.toString());
        takeOut();

        out.reset();
        assertEquals("gemma-4-e4b", install("0", out), out.toString());
        assertTrue(Files.readString(ModelServer.dir().resolve("run.sh")).contains("--gpus '\"device=0\"' "));
        takeOut();

        out.reset();
        assertEquals("qwen3.8-27b", install(cards.get(2).uuid(), out), out.toString());
        run = Files.readString(ModelServer.dir().resolve("run.sh"));
        assertTrue(run.contains("--gpus '\"device=" + cards.get(2).uuid() + "\"' ") && run.contains(" -c 65536 --parallel 2 "), "by its identifier, card 2's setting: " + run);
    }

    /** What this program's own model holds is counted as free on the card it is on, and on no other; another program's process never. */
    @Test
    void whatThisProgramsOwnModelHoldsIsFreeOnlyOnItsOwnCard() {
        cards.set(1, new Card(1, cards.get(1).uuid(), 49_140, 27_000));
        own.put(ModelServer.CONTAINER, new long[]{5151, 1, 20_000});   // this program's model, loaded on card 1
        assertEquals(47_000, ModelServer.freeMiB("1"), 1e-9, "its own model counted as free on its card: an install given again chooses the same");
        assertEquals(24_000, ModelServer.freeMiB("2"), 1e-9, "and not on another card");
        assertEquals(8_000, ModelServer.freeMiB("0"), 1e-9, "another program's process on card 0 is not free");
    }

    /** A name nvidia-smi does not list: one sentence with the cards it does list, and nothing is fetched, written, started or set. */
    @Test
    void aCardThisMachineDoesNotHaveIsSaidAndNothingIsSetUp() throws Exception {
        var out = new ByteArrayOutputStream();
        assertEquals(1, ModelServer.command(new String[]{"model", "install", "--gpu", "7"}, 1, new PrintStream(out, true, StandardCharsets.UTF_8)));
        assertEquals("  The model could not be set up: this machine has no graphics card 7, which --gpu names. Its cards, as nvidia-smi lists them: card 0 (NVIDIA RTX A4000, 8 GB), "
                + "card 1 (NVIDIA RTX A4000, 48 GB) and card 2 (NVIDIA RTX A4000, 24 GB). Nothing was set up. To set the model up on one of them: researchzosho model install --gpu <its number>\n", out.toString(StandardCharsets.UTF_8));
        assertFalse(Files.exists(ModelServer.dir()) || Files.exists(ModelServer.modelsDir()), "nothing written");
        assertTrue(ran.stream().allMatch(c -> c.get(0).equals("nvidia-smi") || c.equals(List.of("docker", "info", "--format", "{{.Runtimes}}")) || String.join(" ", c).contains("MemTotal")),
                "only asked, nothing fetched, started or made: " + ran);
        assertNull(Config.stored("RESEARCHZOSHO_DRIVE"), "the library's settings as they were");
        assertEquals(1, ModelServer.command(new String[]{"model", "install", "--gpu", "GPU-ffffffff-0000-4000-8000-000000000000"}, 1, new PrintStream(new ByteArrayOutputStream(), true)), "an identifier it does not list, the same");
        // a list of cards, which Docker takes too: refused only for the one nvidia-smi does not list
        out.reset();
        assertEquals(1, ModelServer.command(new String[]{"model", "install", "--gpu", "0,7"}, 1, new PrintStream(out, true, StandardCharsets.UTF_8)));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("  The model could not be set up: this machine has no graphics card 7, which --gpu names."), out.toString());
        assertNull(ModelServer.cardMissing("0,1"), "two cards it lists: set up as before");
        assertNull(ModelServer.card("0,1"), "and read as before, by the first card");
        assertEquals(8_000, ModelServer.freeMiB("0,1"), 1e-9);
    }

    /** A model that does not load on the named card is said with that card's numbers, not the first card's or the largest's. */
    @Test
    void aModelThatDoesNotLoadIsSaidWithTheNumbersOfTheCardItWasFor() throws Exception {
        modelSays = "!it returned HTTP 500: upstream command exited prematurely";
        startSays = "E ggml_backend_cuda_buffer_type_alloc_buffer: allocating 1346.03 MiB on device 0: cudaMalloc failed: out of memory\nE srv  server_run_i: exiting due to model loading error\n";
        var out = new ByteArrayOutputStream();
        String r = install("2", out);
        assertTrue(r.startsWith("!it did not start, because it does not fit in the graphics card's memory: the card has 24 GB, 23.4 GB of it free now, and the model's program ran out of it while it started"), r + "\n" + out);
    }
}
