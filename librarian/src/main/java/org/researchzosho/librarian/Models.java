package org.researchzosho.librarian;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Which model to run, by the graphics card's memory — MEASURED, not read off a leaderboard. On 2026-09-10/11 the same
 * two research questions were run from empty libraries through nineteen drives, and each write-up was judged by what
 * the librarian could do with it: the facts right, claims extracted, citations the checker could read. The table is
 * that result. {@code researchzosho models} prints the row for this machine's card; setup shows it when no model
 * server answers. The serving lines are llama.cpp's server image, which is what the measurements ran on.
 */
public final class Models {

    private Models() { }

    /** One measured choice. {@code file} is the exact GGUF, {@code serve} the command that ran it. */
    public record Choice(String model, String file, String note, String serve) { }

    /**
     * A model `model install` sets up, as the measured sizes have it ({@link ModelServer#SIZES}): {@code card}, from what memory free on the
     * graphics card it is set up; {@code minGb}, the smallest card in whole GB it is set up on; {@code choices}, the model itself first (its
     * note says what each of its settings needs), then the models measured on the same questions beside it that `model install` does not
     * set up. Nothing here is a second table of sizes: every size is worked out from the measured ones.
     */
    public record Tier(String card, int minGb, List<Choice> choices) { }

    static String llama(String hf, String file, int ctx, int parallel, String extra) {
        return "docker run -d --name researchzosho-model --gpus all -p 127.0.0.1:8080:8080 -v ~/models:/m ghcr.io/ggml-org/llama.cpp:server-cuda"
                + " -m /m/" + file + " --host 0.0.0.0 --port 8080 --jinja -c " + ctx + " --parallel " + parallel + " -ngl 99 --flash-attn on" + (extra.isEmpty() ? "" : " " + extra)
                + "\n    (the file: " + address(hf, file) + ")";
    }

    /** Where a file is: at the revision a model row pins it to, for a file `model install` installs; on main for the others. */
    static String address(String hf, String file) {
        for (ModelServer.Row r : ModelServer.ROWS) if (r.hf().equals(hf) && r.file().equals(file)) return r.url();
        return "https://huggingface.co/" + hf + "/resolve/main/" + file;
    }

    /**
     * What was seen of each model `model install` sets up when it was measured on research questions (2026-09 to 2026-11), by its row:
     * its name for a person and the note. No size is said here: what each needs of the card is the measured sizes' to say ({@link #needs}).
     * The experts-in-RAM model was measured against the rows it replaces on four questions (2026-09-18/19): gpt-oss-20b answered fast and
     * wrong with nothing cited, the 9B could not finish a write-up in its window, and this one did real research at about twice the 27B's
     * speed, citing a little more loosely than the 27B (20% of cited sentences marked by the checker against 14%).
     */
    static final Map<String, String[]> SEEN = Map.of(
        "qwen3.8-27b", new String[]{"Qwen3.8-27B at 4-bit", "the reference: the deepest answers, the most claims, the most citations the checker can read; 17 GB file"},
        "qwen3.6-35b-a3b", new String[]{"Qwen3.6-35B-A3B at 4-bit, experts in RAM", "a 35B-class model that uses about 3B of its weights for each token, so its experts run from RAM; 22 GB file. "
                + "A 16 GB card read 1,700 tokens a second and wrote 33; an 8 GB laptop card 700 and 28. `researchzosho model install` sets it up with the flags that matter "
                + "(how many layers stay in RAM, the batch, one thread on each fast core)"},
        "gpt-oss-20b", new String[]{"gpt-oss-20b", "right, 8 claims, about 5 minutes a question; the choice when speed matters"},
        "qwen3.5-9b", new String[]{"Qwen3.5 9B at 4-bit", "right and deep, 10 claims, half its citations readable, about 11 minutes a question"},
        "gemma-4-e4b", new String[]{"Gemma 4 E4B at 4-bit", "right, 9 claims, the best citation reader of the small models, about 6 minutes a question"},
        "gemma-4-e2b", new String[]{"Gemma 4 E2B at 4-bit", "the claims came out right, but its write-ups were headings with no text. A hosted API is the better answer this small"});

    /**
     * Models measured on the same questions that `model install` does not set up, beside the model whose cards they suit. Their sizes are
     * as they were measured with them (2026-09, one 16k slot unless said), not by the method of the installer's sizes.
     */
    static final Map<String, List<Choice>> ALSO = Map.of(
        "gpt-oss-20b", List.of(
            new Choice("Gemma 4 26B-A4B at 4-bit", "gemma-4-26B-A4B-it-UD-IQ4_XS.gguf", "right and the most careful writer, 10 claims, about nine times slower; 14.6 GB in use (measured 2026-09)",
                llama("unsloth/gemma-4-26B-A4B-it-GGUF", "gemma-4-26B-A4B-it-UD-IQ4_XS.gguf", 32768, 2, "")),
            new Choice("Gemma 4 12B at 4-bit", "gemma-4-12b-it-Q4_K_M.gguf", "right, 10 claims, six times slower; 9 GB in use (measured 2026-09), the most room for context",
                llama("unsloth/gemma-4-12b-it-GGUF", "gemma-4-12b-it-Q4_K_M.gguf", 32768, 2, ""))),
        "qwen3.5-9b", List.of(
            new Choice("Gemma 4 12B, smaller 4-bit file", "gemma-4-12b-it-IQ4_XS.gguf", "right, 10 claims, about 30 minutes a question; 7.3 GB in use with one 16k slot (measured 2026-09)",
                llama("unsloth/gemma-4-12b-it-GGUF", "gemma-4-12b-it-IQ4_XS.gguf", 16384, 1, ""))));

    /** A size in GB for a person: MiB, rounded up to a tenth of a GB, so a card with that much free holds it. */
    static String gbUp(double mib) { return ModelServer.gb(Math.ceil(mib / 102.4) / 10); }

    /**
     * What each setting of {@code row} needs free on the graphics card, worked out from the measured sizes as `model install` works them
     * out: what the model holds, its picture reader where that is on the card, the embeddings server beside it, and the gigabyte kept spare.
     */
    static String needs(ModelServer.Row row) {
        ModelServer.Sizes s = ModelServer.SIZES.get(row.name());
        double embed = ModelServer.EMBED_GB * 1024, spare = ModelServer.HEAD_MIB;
        List<String> said = new ArrayList<>();
        if (row.moe() != null) {
            for (ModelServer.Held h : s.offered())
                said.add(ModelServer.requests(h.parallel()) + (h.batch() != null ? " (reading long pages in smaller pieces)" : "") + " from " + gbUp(h.withoutPicture() + embed + spare) + " GB");
            return "Set up for " + String.join(", ", said) + " free on the card and " + row.moe().minRamGb() + " GB of RAM, on Linux and Windows, with every layer of its experts and its picture reader in RAM; "
                    + "its picture reader on the card takes " + gbUp(s.pictureMiB()) + " GB more, and each " + String.format(Locale.ROOT, "%.2f", s.layerMiB() / 1024.0) + " GB more puts one more of its "
                    + row.moe().layers() + " layers of experts on the card. These count the embeddings server beside it (" + ModelServer.gb(ModelServer.EMBED_GB) + " GB) and a gigabyte kept spare." + aloneSaid(row);
        }
        boolean pictures = ModelServer.VISION.containsKey(row.name());
        for (ModelServer.Held h : s.offered()) said.add(ModelServer.requests(h.parallel()) + " from " + gbUp((pictures ? h.withPicture() : h.withoutPicture()) + embed + spare) + " GB");
        ModelServer.Held least = s.offered().get(s.offered().size() - 1);
        String inRam = pictures && least.withoutPicture() >= 0 ? "; " + ModelServer.requests(least.parallel()) + " with its picture reader in RAM from " + gbUp(least.withoutPicture() + embed + spare) + " GB" : "";
        String alone = "";
        if (row.equals(ModelServer.ROWS.get(ModelServer.ROWS.size() - 1)))   // the smallest: where nothing fits beside the embeddings server, it gives way
            alone = " Where no model fits beside the embeddings server, the embeddings server is not set up: then " + ModelServer.requests(least.parallel()) + " from "
                    + gbUp((pictures ? least.withPicture() : least.withoutPicture()) + spare) + " GB" + (pictures ? ", with its picture reader in RAM from " + gbUp(least.withoutPicture() + spare) + " GB" : "") + ".";
        return "Set up for " + String.join(", ", said) + " free on the card" + inRam + ". These count the embeddings server beside it (" + ModelServer.gb(ModelServer.EMBED_GB) + " GB) and a gigabyte kept spare." + alone + aloneSaid(row);
    }

    /**
     * The least a card must have free, in MiB, for the installer to give it {@code row} with the embeddings server given way to it, or -1
     * when it never does: asked of the installer's own choice ({@link ModelServer#suggestedFor}) for cards from 2 to 48 GB in steps of a
     * twentieth of a gigabyte, with little RAM and with much, so that this text cannot say another rule than the one that installs.
     */
    static double aloneFrom(ModelServer.Row row) {
        if (row.equals(ModelServer.ROWS.get(ModelServer.ROWS.size() - 1))) return -1;   // the smallest has its own sentence: nothing fits beside the embeddings server
        for (int step = 40; step <= 960; step++)   // 2 GB to 48 GB
            for (double ram : new double[]{16, 64}) {
                ModelServer.Fit f = ModelServer.suggestedFor(step * 51.2, ram, true, null, false);   // a card's own memory, on whatever system this runs
                if (f != null && !f.embeds() && f.row().name().equals(row.name())) return Math.ceil(step / 2.0) * 102.4;   // up to the tenth of a gigabyte that holds it
            }
        return -1;
    }

    /** What is said of a model that is set up without the embeddings server where only the smallest model would fit beside it; "" of the others. */
    static String aloneSaid(ModelServer.Row row) {
        double from = aloneFrom(row);
        return from < 0 ? "" : " Where only the smallest model would fit beside the embeddings server, the embeddings server is not set up and this model is, from " + ModelServer.gb(Math.round(from / 102.4) / 10.0)
                + " GB free on the card: the library then searches by words.";
    }

    /** From what memory free on the card a row is set up at all (its least need, the embeddings server given way for the smallest row), and its heading. */
    static String card(ModelServer.Row row) {
        String name = SEEN.get(row.name())[0];
        ModelServer.Sizes s = ModelServer.SIZES.get(row.name());
        ModelServer.Held least = s.offered().get(s.offered().size() - 1);
        boolean smallest = row.equals(ModelServer.ROWS.get(ModelServer.ROWS.size() - 1));
        double from = (least.withoutPicture() >= 0 ? least.withoutPicture() : least.withPicture()) + (smallest ? 0 : ModelServer.EMBED_GB * 1024) + ModelServer.HEAD_MIB;
        double alone = aloneFrom(row);
        // set up from less where the embeddings server gives way to it: the same figure as that sentence gives (aloneSaid)
        String fromGb = alone >= 0 && alone < from ? ModelServer.gb(Math.round(alone / 102.4) / 10.0) : gbUp(from);
        return row.moe() != null ? name + ": from " + fromGb + " GB free on the graphics card and " + row.moe().minRamGb() + " GB of RAM (Linux and Windows)"
                : name + ": from " + fromGb + " GB free on the graphics card";
    }

    /** One tier for each model `model install` sets up, in the installer's order (best first). */
    public static final List<Tier> TIERS = tiers();

    static List<Tier> tiers() {
        List<Tier> out = new ArrayList<>();
        for (ModelServer.Row r : ModelServer.ROWS) {
            String[] seen = SEEN.get(r.name());
            List<Choice> choices = new ArrayList<>();
            ModelServer.Held top = ModelServer.SIZES.get(r.name()).settings().get(0);
            choices.add(new Choice(seen[0], r.file(), seen[1] + ". " + needs(r), r.moe() != null ? "researchzosho model install" : llama(r.hf(), r.file(), top.ctx(), top.parallel(), top.extra(r))));
            choices.addAll(ALSO.getOrDefault(r.name(), List.of()));
            out.add(new Tier(card(r), r.minGb(), List.copyOf(choices)));
        }
        return List.copyOf(out);
    }

    /** The tier of the model `model install` sets up on a card with {@code gb} free and nothing else on it, with no RAM for experts; null when none fits. */
    public static Tier tierFor(double gb) {
        ModelServer.Fit f = choice(gb * 1024, 0, true);
        return f == null ? null : TIERS.get(ModelServer.ROWS.indexOf(ModelServer.baseRow(f.row().name())));
    }

    /** The installer's own choice ({@link ModelServer#suggestedFor}), the embeddings server giving way exactly where an install lets it. */
    static ModelServer.Fit choice(double freeMiB, double ram, boolean embeds) { return ModelServer.suggestedFor(freeMiB, ram, embeds, null); }

    /** The line for the model a card gets: its name and note, the setting it gets on this card and what that needs, and the command that serves it. */
    static String chosenSaid(ModelServer.Fit f, Gpu g) {
        ModelServer.Row r = f.row();
        String[] seen = SEEN.get(r.name());
        String placement = f.placement().isEmpty() ? "" : f.placement() + " ";
        return seen[0] + ": " + seen[1] + ". On a card this size with nothing else on it, `researchzosho model install` sets it up for " + ModelServer.requests(r.parallel())
                + (f.picturesOnCard() || !ModelServer.VISION.containsKey(r.name()) ? "" : ", its picture reader in RAM")
                + (f.embeds() ? "" : ", without the embeddings server, which does not fit beside it") + "; that needs " + gbUp(f.needMiB()) + " GB of the card free.\n    "
                + forGpu(llama(r.hf(), r.file(), r.ctx(), r.parallel(), (placement + r.extra()).strip()), g);
    }

    /** This machine's GPU, as the kernel tells it, through the Searx runner seam so a test's fake machine decides. */
    public static Gpu gpu() { return Gpu.detect(cmd -> { Searx.Result r = Searx.runner.run(cmd); return new ModelServer.Result(r.code(), r.out()); }); }

    /**
     * This machine's GPU memory, in GB: an NVIDIA card's as nvidia-smi measures it, or what the kernel says is set aside for an AMD GPU,
     * or for AMD graphics built into the processor what a model may take on them ({@link ModelServer#integratedGb}); 0 when there is none.
     */
    public static double cardGb() { Gpu g = gpu(); return g.integrated() ? ModelServer.integratedGb(g, ModelServer.ramGb()) : g.gb(); }

    /** The recommendation for the machine this runs on: its GPU's memory, and the serve commands in the form its GPU takes. */
    public static String describeThisMachine() {
        if (ModelServer.budgetIsRamShare()) return describeRamShare(ModelServer.budgetGb());
        Gpu g = gpu();
        // the embeddings server beside the model as `model install` sets one up here: always on macOS and Windows; on Linux where its program
        // has a version for the card (asked through the same seam as the card itself)
        boolean embeds = ModelServer.os != ModelServer.Os.linux || g.kind() != Gpu.Kind.none && !Embed.tag().startsWith("cpu");
        return describe(g.gb(), g, g.gb() * 1024, embeds);
    }

    /** A serve command as this GPU takes it: CUDA's {@code --gpus all} and image on an NVIDIA card; the render devices and the ROCm or Vulkan image on an AMD or Intel one. */
    static String forGpu(String serve, Gpu g) {
        if (g.kind() != Gpu.Kind.amd && g.kind() != Gpu.Kind.intel) return serve;
        String devices = g.instinct() ? "--device /dev/kfd --device /dev/dri --group-add video" : "--device /dev/dri --group-add video";
        return serve.replace("--gpus all", devices).replace("llama.cpp:server-cuda", "llama.cpp:server-" + g.build());
    }

    /** The recommendation as a person reads it: the card, the choices for it, how to serve one, and what to put in setup. */
    public static String describe(double gb) { return describe(gb, Gpu.NONE); }

    /** The same, for a card of {@code gb} with nothing else on it, with the embeddings server beside the model (as most cards have it). */
    public static String describe(double gb, Gpu g) { return describe(gb, g, gb * 1024, true); }

    /**
     * The recommendation for a card of {@code gb} with {@code freeMiB} free, with the embeddings server beside the model or not
     * ({@code embeds}, as this machine installs one): the model `model install` sets up and at what setting ({@link ModelServer#choose}), the
     * models measured beside it, and how to serve one by hand.
     */
    static String describe(double gb, Gpu g, double freeMiB, boolean embeds) {
        StringBuilder b = new StringBuilder();
        double ram = ModelServer.ramGb();
        ModelServer.Fit fit = gb > 0 ? choice(freeMiB, ram, embeds) : null, whole = gb > 0 ? choice(freeMiB, 0, embeds) : null;   // with the RAM for experts, and with the model wholly on the card
        if (gb <= 0) b.append("No GPU with memory of its own was found on this machine: an NVIDIA card that nvidia-smi can measure, or an AMD chip with memory set aside for it.\n");
        else b.append(String.format("This machine's card has %.0f GB.%n", gb));
        boolean expertsInRam = fit != null && fit.row().moe() != null;
        if (expertsInRam) b.append(String.format("It has %.0f GB of RAM, which changes the choice: a model that keeps its experts in RAM runs here.%n  ", ram)).append(chosenSaid(fit, g)).append("\n");
        if (whole == null && !expertsInRam) {
            b.append("Nothing measured runs in that. Use a hosted model server for the research runs (setup asks for its address and key); everything else stays on this machine.\n");
        } else if (whole != null) {
            Tier t = TIERS.get(ModelServer.ROWS.indexOf(ModelServer.baseRow(whole.row().name())));
            b.append(expertsInRam ? "With the model wholly on the card, the measured choice" : "Measured choice").append(t.choices().size() > 1 ? "s" : "").append(" for this card, best first:\n");
            b.append("  ").append(chosenSaid(whole, g)).append("\n");
            for (Choice c : t.choices().subList(1, t.choices().size())) b.append("  ").append(c.model()).append(": ").append(c.note()).append("\n    ").append(forGpu(c.serve(), g)).append("\n");
            b.append("Then give setup the address http://127.0.0.1:8080. The pages, the index and the library stay on this machine whatever drives them.\n");
            // on Linux `model install` sets the model server up with no way out to the network (0.8.1); a line by hand does not, and says so
            if (ModelServer.os == ModelServer.Os.linux) { Chrome ch = Chrome.now(); b.append(ch.sentences(List.of(ch.t("Each docker run line above starts the model server with the network open to it."), ch.t("researchzosho model install sets it up with no way out.")))).append('\n'); }
        }
        b.append("All rows: researchzosho models --all. Measured on the same two questions from empty libraries; one run each, so this is the shape of the field, not a ranking.\n");
        return b.toString();
    }

    /**
     * What `model install` sets up where the model's memory is a share of the computer's RAM ({@link ModelServer#budgetIsRamShare}): the choice
     * by the size of that share, from {@link ModelServer#MIN_GB_BEFORE} and each row's one setting, as {@link ModelServer#asBefore} makes it.
     * The same words in `researchzosho models`, MODELS.md and the site's models page.
     */
    public static String ramShareSaid() {
        List<String> rows = new ArrayList<>();
        for (ModelServer.Row r : ModelServer.ROWS)
            rows.add(SEEN.get(r.name())[0].replace(", experts in RAM", " with its experts in RAM") + " from " + ModelServer.MIN_GB_BEFORE.get(r.name()) + " GB"
                    + (r.moe() != null ? " and " + r.moe().minRamGb() + " GB of RAM (not on a Mac)" : "") + ", for " + ModelServer.requests(r.parallel()));
        return "On a Mac, on Windows without an NVIDIA card and on Linux with graphics built into the processor (Intel's, or AMD's in a Ryzen), the model's memory is a share of the computer's RAM: "
                + "seven tenths of a Mac's memory, half the RAM on the others (at most " + (int) ModelServer.INTEL_GB + " GB with an Intel chip or an AMD one, except a Ryzen AI MAX; "
                + "an AMD chip also has what the BIOS set aside for it, and never borrows more than the system lets it). There `researchzosho model install` chooses by the size of that share: "
                + String.join("; ", rows) + ".";
    }

    /** `researchzosho models` on a machine whose model's memory is a share of its RAM: that share, and the model `model install` sets up in it. */
    static String describeRamShare(double budgetGb) {
        StringBuilder b = new StringBuilder(String.format("The model's memory on this machine is a share of its RAM: about %.0f GB.%n", budgetGb));
        ModelServer.Row r = ModelServer.rowBefore(budgetGb, ModelServer.ramGb());
        if (r == null) b.append("Nothing measured runs in that. Use a hosted model server for the research runs (setup asks for its address and key); everything else stays on this machine.\n");
        else b.append("`researchzosho model install` sets up ").append(SEEN.get(r.name())[0]).append(" here, for ").append(ModelServer.requests(r.parallel())).append(": ").append(SEEN.get(r.name())[1]).append(".\n");
        b.append(ramShareSaid()).append("\nAll rows: researchzosho models --all.\n");
        return b.toString();
    }

    public static String describeAll() {
        StringBuilder b = new StringBuilder("What `researchzosho model install` sets up, by the memory free on the graphics card (the card's memory, not the computer's RAM), best first. "
                + "The sizes were measured on " + ModelServer.SIZES_MEASURED + ".\n");
        for (Tier t : TIERS) {
            b.append("\n").append(t.card()).append(":\n");
            for (Choice c : t.choices()) b.append("  ").append(c.model()).append(": ").append(c.note()).append("\n");
        }
        b.append("\n").append(ramShareSaid()).append("\n");
        b.append("\nMeasured and not recommended: Qwen3 14B and Mistral Small 24B (a fact wrong each; Mistral needs 19 GB), the 27B at 3-bit (slow, under-finds), Qwen3 8B and Llama 3.1 8B (thin), Granite 4.1 8B (right, but 9.4 GB in use with one 16k slot, so not an 8 GB fit, and one unit slip), Phi-4-reasoning-plus, Falcon-H1 7B, SmolLM3 3B, LFM2 8B and Granite 4.0 micro (copied the prompt, answered without sources, or got the facts wrong).\n");
        b.append("researchzosho models prints the row for this machine's card with the command that serves it.\n");
        return b.toString();
    }
}