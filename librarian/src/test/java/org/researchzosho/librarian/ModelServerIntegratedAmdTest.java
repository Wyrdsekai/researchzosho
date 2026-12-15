package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A Linux machine whose graphics are AMD's, built into the processor: the model's memory is what the BIOS set aside for them and what
 * they may borrow of the RAM, not the set-aside alone. Until 2026-12-11 a Ryzen AI MAX with 128 GB, half a gigabyte set aside and 110 GB
 * to borrow was "a graphics card with 1 GB", and `model install` said that no model fits it.
 */
class ModelServerIntegratedAmdTest {

    @TempDir Path sys;
    final Path realDrm = Gpu.SYS_DRM, realKfd = Gpu.SYS_KFD, realDev = Gpu.DEV;
    final ModelServer.Runner realRunner = ModelServer.runner;
    final Searx.Runner realSearx = Searx.runner;
    final ModelServer.Os realOs = ModelServer.os;
    long ramKb;

    @BeforeEach void standIn() throws Exception {
        for (String d : new String[] {"drm", "kfd", "dev/dri"}) Files.createDirectories(sys.resolve(d));
        Gpu.SYS_DRM = sys.resolve("drm"); Gpu.SYS_KFD = sys.resolve("kfd"); Gpu.DEV = sys.resolve("dev");
        ModelServer.os = ModelServer.Os.linux;
        // Docker with no NVIDIA runtime, no nvidia-smi, and the RAM the test names
        ModelServer.runner = cmd -> {
            String all = String.join(" ", cmd);
            if (all.contains("MemTotal")) return new ModelServer.Result(0, ramKb * 1024 + "\n");
            if (cmd.get(0).equals("docker") && all.contains("{{.Runtimes}}")) return new ModelServer.Result(0, "map[io.containerd.runc.v2:{} runc:{}]\n");
            return new ModelServer.Result(127, cmd.get(0) + ": not found");
        };
        Searx.runner = cmd -> { ModelServer.Result r = ModelServer.runner.run(cmd); return new Searx.Result(r.code(), r.out()); };
    }
    @AfterEach void restore() { Gpu.SYS_DRM = realDrm; Gpu.SYS_KFD = realKfd; Gpu.DEV = realDev; ModelServer.runner = realRunner; Searx.runner = realSearx; ModelServer.os = realOs; }

    void chip(String pciId, long setAsideBytes, long borrowBytes, String gfxTargetVersion, long ramKb) throws Exception {
        Path d = sys.resolve("drm").resolve("card1").resolve("device");
        Files.createDirectories(d);
        Files.writeString(d.resolve("vendor"), "0x1002\n"); Files.writeString(d.resolve("device"), pciId + "\n");
        Files.writeString(d.resolve("mem_info_vram_total"), setAsideBytes + "\n"); Files.writeString(d.resolve("mem_info_gtt_total"), borrowBytes + "\n");
        Files.createDirectories(sys.resolve("kfd").resolve("1")); Files.writeString(sys.resolve("kfd").resolve("1").resolve("properties"), "gfx_target_version " + gfxTargetVersion + "\n");
        this.ramKb = ramKb;
    }

    @Test
    void aRyzenAiMaxWithHalfAGigabyteSetAsideIsOfferedTheLargestModel() throws Exception {
        chip("0x1586", 536870912L, 118111600640L, "110501", 131010600L);   // the figures of the machine itself
        assertEquals(62, (int) ModelServer.budgetGb(), "half a gigabyte set aside and half of 124.9 GB of RAM: less than the 110 GB it may borrow");
        assertTrue(ModelServer.budgetIsRamShare());
        assertNull(ModelServer.unsupported());
        ModelServer.Fit f = ModelServer.suggested(null);
        assertNotNull(f, "a model is offered");
        assertEquals("qwen3.8-27b", f.row().name());
        assertTrue(f.asBefore(), "chosen by the share of the RAM, as on a Mac: nothing was measured on such a machine");
        assertEquals(62 * 1024, (int) ModelServer.cardMiB());
        assertEquals(62, (int) Models.cardGb(), "setup takes it for a card worth the name");
        String said = Models.describeThisMachine();
        assertTrue(said.startsWith("The model's memory on this machine is a share of its RAM: about 62 GB."), said);
        assertTrue(said.contains("except a Ryzen AI MAX"), said);
        assertFalse(said.contains("1 GB"), said);
    }

    @Test
    void theSameChipWithThirtyTwoGigabytesSetAsideKeepsThemAndBorrowsBesides() throws Exception {
        chip("0x1586", 32L << 30, 48L << 30, "110501", 96L << 20);   // 128 GB, 32 of them the chip's own: the system counts 96
        assertEquals(80, (int) ModelServer.budgetGb());
        assertEquals("qwen3.8-27b", ModelServer.suggested(null).row().name());
    }

    @Test
    void aRyzenLaptopsGraphicsStopAtEightGigabytesAsAnIntelChipDoes() throws Exception {
        chip("0x15bf", 2L << 30, 15L << 30, "110003", 31L << 20);   // a Ryzen 7040 with 32 GB
        assertEquals(8, (int) ModelServer.budgetGb());
        assertTrue(ModelServer.budgetIsRamShare());
        assertNull(ModelServer.unsupported());
        ModelServer.Fit f = ModelServer.suggested(null);
        assertNotNull(f);
        assertTrue(f.row().minGb() <= 8, f.row().name());
    }

    @Test
    void aRadeonCardBesideAnyAmountOfRamIsSizedByItsOwnMemory() throws Exception {
        chip("0x744c", 24L << 30, 62L << 30, "110000", 131010600L);
        assertEquals(24, (int) ModelServer.budgetGb());
        assertFalse(ModelServer.budgetIsRamShare());
        assertEquals(24 * 1024, (int) ModelServer.cardMiB());
    }
}
