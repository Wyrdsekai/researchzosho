package org.researchzosho.librarian;

import org.researchzosho.drive.PageGuard;
import org.researchzosho.tools.Outbound;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileLock;
import java.nio.channels.FileChannel;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.researchzosho.Config;
/**
 * The model server on this machine, on demand: a proxy (llama-swap) that starts llama.cpp on the first request and
 * stops it after a quiet spell, so the card is free in between and nothing has to be up all the time. Every program
 * points at the proxy, never at a server directly, so moving the model to another machine is one address.
 *
 * <p>{@code install} picks the measured model for what this machine has, fetches the model file and the proxy, puts
 * llama.cpp behind it, installs the proxy as a service that starts with the person's session on {@link #PORT}, and
 * points this program's drive at it. A proxy that already answers there — the other product's, or this one's from
 * before — is used as it is. On Linux the server is llama.cpp's container for the GPU the kernel names ({@link Gpu}): CUDA on an
 * NVIDIA card (Docker with the NVIDIA runtime), ROCm on an AMD Instinct card, Vulkan on a Radeon, an AMD APU or an Intel GPU
 * (Docker with the kernel's render devices passed through); on
 * macOS its native Metal build sized by unified memory, as a launchd agent; on Windows its Vulkan build, which runs on
 * any card, as a logon task.
 *
 * <p>The seams ({@link #os}, {@link #runner}, {@link #downloader}, {@link #health}) let a test drive every platform's
 * install on any host, without a card, a network, docker or a service manager.
 */
public final class ModelServer {

    private ModelServer() { }

    /**
     * A second model server on one machine, for a trial of the real install beside the machine's own: its port
     * ({@code -Dresearchzosho.model.port}) and the first part of every name it makes on Linux, the containers, the service and the
     * network ({@code -Dresearchzosho.model.name}). Unset, they are what they always were.
     */
    static final String NAMED = System.getProperty("researchzosho.model.name", "researchzosho");
    public static final int PORT = Integer.getInteger("researchzosho.model.port", 8211);
    public static final String URL = "http://127.0.0.1:" + PORT;
    public static final String UNIT = NAMED + "-model";                         // systemd --user unit (Linux)
    public static final String LABEL = "org.researchzosho.model";             // launchd agent (macOS)
    public static final String TASK = "ResearchZoshoModel";                     // scheduled task (Windows)
    public static final String CONTAINER = NAMED + "-model";
    /** The Docker network the model's and the embeddings' containers are on when they have no way out ({@link Shut}). */
    public static final String NETWORK = NAMED + "-model-shut";
    public static final String SWAP_VERSION = "255";
    public static final String LLAMA_BUILD = "b10929";
    /**
     * The chat model's idle minutes before llama-swap unloads it (0.8.0 review, round C2: the owner's "5 - 10 min"); a setting changes
     * it ({@link #MODEL_IDLE}), and so does `model install --idle-minutes`. Before 0.8.0 it was {@link #OLD_DEFAULT_IDLE_MINUTES}.
     */
    public static final int DEFAULT_IDLE_MINUTES = 10, OLD_DEFAULT_IDLE_MINUTES = 20;
    /** The setting of the chat model's idle minutes on this machine's model server. */
    public static final String MODEL_IDLE = "RESEARCHZOSHO_MODEL_IDLE_MINUTES";

    /** The chat model's idle minutes as set ({@link #MODEL_IDLE}); null when unset or not a number. */
    static Integer idleSet() {
        String v = Config.get(MODEL_IDLE);
        try { return v == null || v.isBlank() ? null : Math.max(0, Integer.parseInt(v.strip())); } catch (NumberFormatException e) { return null; }
    }

    /**
     * The chat model's idle minutes for an install whose plan says {@code m}: the setting, else the person's own (`idle_chosen=yours`, or
     * a number that was never a default), else this release's default: an install from before whose minutes were the old default moves.
     */
    static int chatIdle(Map<String, String> m) {
        Integer set = idleSet();
        if (set != null) return set;
        int had;
        try { had = Integer.parseInt(m.getOrDefault("idle_minutes", String.valueOf(DEFAULT_IDLE_MINUTES)).strip()); } catch (NumberFormatException e) { had = DEFAULT_IDLE_MINUTES; }
        if ("yours".equals(m.get("idle_chosen"))) return had;
        return had == OLD_DEFAULT_IDLE_MINUTES || had == DEFAULT_IDLE_MINUTES ? DEFAULT_IDLE_MINUTES : had;
    }

    /** The plan's line that says the idle minutes are the person's own: when they are not this release's default. */
    static String idleChosen(int idleMinutes) { return idleMinutes == DEFAULT_IDLE_MINUTES ? "" : "idle_chosen=yours\n"; }

    /** The embeddings server beside the model: the same address, model name "embed" (Embeddings' default), never idles out. */
    public static final String EMBED_NAME = "embed";
    public static final String EMBED_CONTAINER = NAMED + "-model-embed";
    public static final String EMBED_FILE = "Qwen3-Embedding-0.6B-Q8_0.gguf";
    /** The embeddings model's GGUF for llama.cpp, at a revision of its repository like every model file ({@link Row}). */
    public static final String EMBED_REPO = "Qwen/Qwen3-Embedding-0.6B-GGUF", EMBED_REVISION = "d20cf9c16f82914a21dbd9c645f56895fb1d7750";
    public static final String EMBED_URL = fileUrl(EMBED_REPO, EMBED_REVISION, EMBED_FILE);
    public static final String EMBED_SHA256 = "06507c7b42688469c4e7298b0a1e16deff06caf291cf0a5b278c308249c3e439";
    public static final long EMBED_BYTES = 639_150_592L;

    /**
     * The guard model beside the model (2026-12-03): the page check's first screen for its questions about pornography or gore and about
     * step-by-step instructions for a weapon, an explosive, an illegal drug or an exploit ({@link PageGuard}). Qwen3Guard-Gen-0.6B in
     * mradermacher's GGUF conversion, as the chat rows are unsloth's: the maker publishes safetensors only. Apache-2.0. The revision is the
     * repository's commit (last changed 2025-09-26); the sha256 is Hugging Face's own for the file, and the file that was measured.
     */
    public static final String GUARD_NAME = PageGuard.FOUND_MODEL;
    public static final String GUARD_CONTAINER = NAMED + "-model-guard";
    public static final String GUARD_FILE = "Qwen3Guard-Gen-0.6B.Q8_0.gguf";
    public static final String GUARD_REPO = "mradermacher/Qwen3Guard-Gen-0.6B-GGUF", GUARD_REVISION = "2a59799e089fba3807d534a89c6b95bdf38ee76a";
    public static final String GUARD_URL = fileUrl(GUARD_REPO, GUARD_REVISION, GUARD_FILE);
    public static final String GUARD_SHA256 = "127e8833aa16c6839613cd08df5409440302e8c61e90617914b3100f2141411a";
    public static final long GUARD_BYTES = 804_753_920L;
    /**
     * Its context and places: 6,144 tokens for a request (an English excerpt with the guard's template was 918 tokens at the median and
     * 1,187 at the most; 3,000 characters of Japanese, Chinese or Korean can be 3,000 tokens and more), two at once (it answered an
     * excerpt in 0.11 s alone and 0.33 s with four at once). Measured with llama.cpp b12679 on a 16 GB card; in a trial on real pages the
     * excerpts were 474 to 2,250 tokens (the Japanese and Chinese ones the most), and none was too long at 6,144 a slot.
     */
    static final int GUARD_CTX = 12288, GUARD_PARALLEL = 2;
    static final String GUARD_ARGS = "--jinja -c " + GUARD_CTX + " --parallel " + GUARD_PARALLEL + " -ngl 99";
    /** The group that keeps the guard loaded beside the model, as the embeddings model's does: it never swaps the model out. */
    static final String GUARD_GROUP = "screening";

    /** Where the model files are. Every address of a pinned file names a revision of its repository, never main. */
    static final String HUGGING_FACE = "https://huggingface.co";

    /** A file at a revision (a commit) of a Hugging Face repository. */
    static String fileUrl(String repo, String revision, String file) { return HUGGING_FACE + "/" + repo + "/resolve/" + revision + "/" + file; }

    /**
     * Where a request for an address of a pinned file goes: the address itself. The machine's downloader and the release's check
     * ({@link #check}) ask through it; in the test suite it is a port of the loopback where nothing listens, and a test sends it to a
     * stand-in of its own.
     */
    static volatile Function<String, String> reach = Function.identity();

    public enum Os {
        linux, macos, windows;
        static Os detect() {
            String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            return n.contains("win") ? windows : n.contains("mac") || n.contains("darwin") ? macos : linux;
        }
    }

    /**
     * A measured model row: the memory it fits; its file at a revision (a commit) of its Hugging Face repository, with the file's sha256
     * and size as Hugging Face gives them; and the llama.cpp flags the guide names for it. The download names the revision, so a file
     * its publisher replaces under the same name on main changes nothing for an install. The picture file ({@link #VISION}) is taken
     * at the same revision.
     */
    public record Row(String name, int minGb, String hf, String revision, String file, String sha256, long bytes, int ctx, int parallel, String extra, Moe moe) {
        public Row(String name, int minGb, String hf, String revision, String file, String sha256, long bytes, int ctx, int parallel, String extra) { this(name, minGb, hf, revision, file, sha256, bytes, ctx, parallel, extra, null); }
        /** A row for a file on this machine (a file the person named, a plan read back): nothing is downloaded for it. */
        public Row(String name, int minGb, String hf, String file, String sha256, int ctx, int parallel, String extra) { this(name, minGb, hf, "", file, sha256, 0, ctx, parallel, extra, null); }
        /** The file at the row's revision: what install downloads. */
        String url() { return fileUrl(hf, revision, file); }
        /** The file that lets the model read pictures, at the same revision. */
        String visionUrl() { return fileUrl(hf, revision, VISION_FILE); }
    }

    /**
     * A mixture-of-experts model that runs with its experts in RAM: each token uses a few billion of its weights, so the card holds the
     * attention layers and the cache ({@code baseGb}) and as many layers' experts as fit ({@code gbPerLayer} each, of {@code layers}), and
     * the rest stay in RAM, of which the machine needs {@code minRamGb}. Measured 2026-09-18/19 on a 16 GB desktop card and an 8 GB laptop
     * card: 4 GB of card read 1200 and 700 tokens a second and wrote about 30, and ten more gigabytes of card bought 40% of reading speed.
     * {@code baseGb}, {@code gbPerLayer} and {@code wholeGb} are the measured sizes ({@link #SIZES}) in GB: the base at the row's own
     * setting, a layer of experts, and everything on the card with its picture file.
     */
    public record Moe(int minRamGb, int layers, double gbPerLayer, double baseGb, int wholeGb) { }

    // The 27B was measured on Qwen3.8-27B-Q4_K_M.gguf (2026-08-15); unsloth replaced that file with the UD quantization
    // of the same model, and only the UD file resolves now (found by a reviewer, 2026-09-12). `model check` reads every row.
    // On 2026-11-11 (commit acb953b1, "New UD3.1 quants") unsloth replaced the UD file on main under the same name; an install, which
    // asked main, downloaded 16.5 GB that did not match the row and refused it. Each row now names the commit its file is taken at:
    // for the 27B the August revision that still holds the file every 27B number was measured on (a newer quantization is measured
    // before a row moves to it), for the others the commit that last changed their file. Revisions, sha256 and sizes as Hugging Face
    // gave them on 2026-11-26; each row's revision serves its picture file with the bytes VISION pins too.
    // One conversation holds the chat: its tools and instructions are about 16,000 tokens, so 16,384 held none of it (gpt-oss-20b with 32k
    // for two refused the first page the chat read, 2026-11-18). gpt-oss-20b was measured on a 16 GB card: 32k for one loads (13.1 GB for
    // the server), 64k for two does not. The 9B and Gemma 4 E4B by their cache: 32 KiB a token for the 9B (8 of its 32 layers keep one),
    // 16 KiB for E4B (4 of its own 24), so 32k adds 0.5 GB and 0.25 GB to what they used at 16k (5.9 and 3.6 GB). Gemma 4 E2B used its
    // 2 GB card at 16k already, and keeps it.
    // Each row's minGb is the smallest card, in whole GB, that holds the row at its smallest offered setting with nothing else on it (its
    // picture file read from RAM where that was measured, no embeddings server, the gigabyte of head room): from SIZES, which a test holds it to. Its ctx and
    // parallel are its largest setting; an install takes the largest the card it is made on holds (choose).
    public static final List<Row> ROWS = List.of(
        new Row("qwen3.8-27b",  22, "unsloth/Qwen3.8-27B-GGUF",    "4ca720788d1e01f1bff70c033e0d0028fd02e502", "Qwen3.8-27B-UD-Q4_K_M.gguf", "322e194ff79741c7baa497c240f677f54b201b0efab44ca8e50f122b39123482", 16_464_440_224L, 131072, 4, "--chat-template-kwargs '{\"reasoning_effort\":\"low\"}'"),
        new Row("qwen3.6-35b-a3b", 5, "unsloth/Qwen3.6-35B-A3B-GGUF", "edc6f12e7bb90602ca1d34faecbec9844137b7fe", "Qwen3.6-35B-A3B-UD-Q4_K_M.gguf", "ac0e2c1189e055faa36eff361580e79c5bd6f8e76bffb4ce547f167d53e31a61", 22_134_528_992L, 65536, 2, "-b 4096 -ub 4096", new Moe(32, 40, 459 / 1024.0, 4_996 / 1024.0, 24)),
        new Row("gpt-oss-20b",  14, "unsloth/gpt-oss-20b-GGUF",    "a1b6de7b9f9540e2e00885ca1a96614a187c9c3a", "gpt-oss-20b-F16.gguf",       "4e4f9cd88d6456e4f389e7262eca4a8d565211e2b22ece9ca7a8556168ff3c66", 13_792_639_168L,  32768, 1, "--chat-template-kwargs '{\"reasoning_effort\":\"low\"}'"),
        new Row("qwen3.5-9b",    8, "unsloth/Qwen3.5-9B-GGUF",     "99a1b2185534379e6e8b5ec869da25d3e7b3f73c", "Qwen3.5-9B-Q4_K_M.gguf",     "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8",  5_680_522_464L,  32768, 1, "--chat-template-kwargs '{\"enable_thinking\":false}'"),
        new Row("gemma-4-e4b",   5, "unsloth/gemma-4-E4B-it-GGUF", "bfc15c382204943c3a8fff0c750b94ae2364d7a3", "gemma-4-E4B-it-Q4_K_M.gguf", "85a896a047553e842f25297ee5b031d64ff30147d9c4af17b1e4b394cd1fab87",  4_977_171_584L,  32768, 1, ""),
        new Row("gemma-4-e2b",   3, "unsloth/gemma-4-E2B-it-GGUF", "0314792d7f1f7e229411f620751375812bb9faf2", "gemma-4-E2B-it-Q4_K_M.gguf", "740185b21d22ceb83a11c3aa62ad5842ef32c70f6096d756bbee85a1e4ec34b8",  3_106_738_272L,  16384, 1, ""));

    // ---- what each row holds of the card, measured ----

    /** How the sizes below were measured. */
    static final String SIZES_MEASURED = "2026-12-03, on a 48 GB card (49,140 MiB), llama.cpp server-cuda b12679, -ngl 99 --flash-attn on, one container at a time: "
            + "the card memory the model's own process held after one request";

    /**
     * One measured setting of a row: its context and its requests at once ({@code ctx} is shared between them), the batch flags it ran
     * with when they are not the row's own ({@code batch}, null for the row's), and the card memory it held, in MiB: {@code withPicture}
     * with its picture file on the card, {@code withoutPicture} without it; -1 where that was not measured. A row with no picture file has
     * the one number in both. For the row with its experts in RAM it is the base: every layer of experts, and its picture file, in RAM.
     */
    public record Held(int ctx, int parallel, String batch, int withPicture, int withoutPicture, boolean offered) {
        /** A measured setting the installer may choose. */
        public Held(int ctx, int parallel, String batch, int withPicture, int withoutPicture) { this(ctx, parallel, batch, withPicture, withoutPicture, true); }

        /** The setting's batch flags for {@code row}: its own, or the row's. */
        String extra(Row row) {
            if (batch == null) return row.extra();
            String own = row.extra().replaceAll("-b \\d+ -ub \\d+", "").strip();
            return (batch + (own.isEmpty() ? "" : " " + own)).strip();
        }
    }

    /**
     * What a row holds: its measured settings, the largest first; the share of the card its picture file takes ({@code pictureTaken}: not
     * measured for this row, taken from another); for the row with its experts in RAM, each layer of experts on the card.
     */
    public record Sizes(List<Held> settings, int pictureMiB, boolean pictureTaken, int layerMiB) {
        /** The settings the installer may choose, the largest first: a setting measured and not offered ({@link Held#offered}) is kept as a measurement only. */
        public List<Held> offered() { return settings.stream().filter(Held::offered).toList(); }
    }

    /**
     * The 27B was measured with a file 612 MiB larger than the pinned one (the same model in another 4-bit quantization; the difference of
     * the two files' sizes): the pinned file's numbers are the measured ones less that. A number taken, not measured, and said.
     */
    static final int FILE_27B_LARGER_MIB = 612;
    /**
     * The three small rows' picture files were not on the measuring machine: their share of the card is taken as the larger of the two
     * measured (the 27B's 1,136 MiB; the experts-in-RAM row's is 1,108). A number taken, not measured, and said.
     */
    static final int PICTURE_TAKEN_MIB = 1_136;

    /** The rows' sizes, as measured ({@link #SIZES_MEASURED}); only measured settings are listed. */
    static final Map<String, Sizes> SIZES = Map.of(
        // with its picture file at four settings, without it at the smallest (18,052), which makes its picture file 1,136 MiB. One request at a
        // time is a measurement, not a setting it is offered at: it would move a card that holds a model at the settings offered before the
        // sizes were measured (gpt-oss-20b with the guard on a 20 GB card, the 35B for two requests with the RAM) to the 27B for one request,
        // its pictures read from RAM, and nothing measured says that is better. So its picture reader is never put in RAM either.
        "qwen3.8-27b", new Sizes(List.of(
                new Held(131072, 4, null, 25_782 - FILE_27B_LARGER_MIB, -1),
                new Held(98304, 3, null, 23_584 - FILE_27B_LARGER_MIB, -1),
                new Held(65536, 2, null, 21_386 - FILE_27B_LARGER_MIB, -1),
                new Held(32768, 1, null, 19_188 - FILE_27B_LARGER_MIB, 18_052 - FILE_27B_LARGER_MIB, false)), 1_136, false, 0),
        // the base, every expert and the picture file in RAM; its picture file on the card +1,108; each layer of experts +459 (20 of 40
        // measured); everything on the card with its picture file 24,510 at 65536 / 2
        "qwen3.6-35b-a3b", new Sizes(List.of(
                new Held(65536, 2, null, -1, 4_996),
                new Held(32768, 1, null, -1, 4_294),
                new Held(32768, 1, "-b 2048 -ub 2048", -1, 3_558)), 1_108, false, 459),
        "gpt-oss-20b", new Sizes(List.of(new Held(32768, 1, null, 13_264, 13_264)), 0, false, 0),
        // the three small rows measured without their picture files, which are added at the share taken
        "qwen3.5-9b", new Sizes(List.of(new Held(32768, 1, null, 6_378 + PICTURE_TAKEN_MIB, 6_378)), PICTURE_TAKEN_MIB, true, 0),
        "gemma-4-e4b", new Sizes(List.of(new Held(32768, 1, null, 3_884 + PICTURE_TAKEN_MIB, 3_884)), PICTURE_TAKEN_MIB, true, 0),
        "gemma-4-e2b", new Sizes(List.of(new Held(16384, 1, null, 1_914 + PICTURE_TAKEN_MIB, 1_914)), PICTURE_TAKEN_MIB, true, 0));

    /** The card memory kept free beside what the model server holds, in MiB: a desktop draws on the same card. */
    static final int HEAD_MIB = 1024;

    /**
     * What every download must hash to: the model files above, llama-swap's assets from its published checksums, and
     * llama.cpp's pinned build, which publishes none, hashed when the build was pinned. A download that does not match
     * is not installed — the same rule as the one-line installer and the npm launcher. A test may put its own entries here.
     */
    public static final Map<String, String> sums = new ConcurrentHashMap<>(Map.ofEntries(
        Map.entry("llama-swap_255_linux_amd64.tar.gz",   "84aa0df0cf3e302a8591e39de347f64c0c7dce1c3a948df68723a82e1fb4f1d4"),
        Map.entry("llama-swap_255_linux_arm64.tar.gz",   "98686bc626e2d3df3b340b963fd4e4f4d3dd02dcd1bf31f0c777fb09e3053288"),
        Map.entry("llama-swap_255_darwin_arm64.tar.gz",  "d11b4c733da1c64ffd1b955f64b6af92a8c66a443aeeafeef2e84d3bf1fbf531"),
        Map.entry("llama-swap_255_darwin_amd64.tar.gz",  "98383f95298919cd6a73fcb11dadc78d53754bfe5d3de519fdead112f336f707"),
        Map.entry("llama-swap_255_windows_amd64.zip",    "14b40b2e11479af9a83dec3ac2bf7f82864e62099f012b171591b871b9f88aae"),
        Map.entry("llama-b10929-bin-macos-arm64.tar.gz", "d2367a6381911313944cf6e52da44b1d62a5c239f7a79fd4ddeb4001c301544b"),
        Map.entry("llama-b10929-bin-macos-x64.tar.gz",   "09621ac7f7636a6577075aba3bf40db4e22203aa2cac87c2dff7532982f89313"),
        Map.entry("llama-b10929-bin-win-vulkan-x64.zip", "0527be2bcb79797337c4c500e6c25a62e0cdb572b14ef2db1066c94706208936")));
    /**
     * What every download must be in size, in bytes, where it is recorded: the model files, their picture files and the embeddings
     * model's, as Hugging Face gives them. A download of another size is refused without being hashed. A test may put its own entries here.
     */
    public static final Map<String, Long> sizes = new ConcurrentHashMap<>();

    /** The sha256 and the size of a pinned file. */
    record Pin(String sha256, long bytes) { }

    /** The picture file's name in each row's repository. */
    static final String VISION_FILE = "mmproj-F16.gguf";

    /**
     * The file that lets a model read pictures (llama.cpp's --mmproj), by row: {@link #VISION_FILE} of the row's own repository at the
     * row's revision, about 1 GB, with its sha256 and size as Hugging Face gives them. A row without one reads text only.
     */
    static final Map<String, Pin> VISION = Map.of(
        "qwen3.8-27b", new Pin("cbb841a9ee0636b2ec172f5bb8df2ea8dfeb01e90fe7c6126581d662a0b4e43e", 927_607_488L),
        "qwen3.6-35b-a3b", new Pin("8971ee4f331ff0a4c609374f32984b3d4e6dc086c0aa35f1d637fad1829e887f", 899_283_680L),
        "qwen3.5-9b",  new Pin("f70dc3509053962b0d0d3ee8a7eacebf5d60aa560cad78254ae8698516ae029f", 918_166_080L),
        "gemma-4-e4b", new Pin("ddf46c21d7078e95338cfc22306b19b276a29a5ad089023449dd54d4b6170a51", 990_372_672L),
        "gemma-4-e2b", new Pin("140be8d7849741f88c50757d529b84373ee8e27052cc2236855b537f4a8215fa", 985_654_080L));

    static Path visionFile(Row row, Path modelFile) { return modelFile.toAbsolutePath().getParent().resolve("mmproj-" + row.name() + "-F16.gguf"); }

    static {
        for (Row r : ROWS) { sums.put(r.file(), r.sha256()); sizes.put(r.file(), r.bytes()); }
        sums.put(EMBED_FILE, EMBED_SHA256); sizes.put(EMBED_FILE, EMBED_BYTES);
        sums.put(GUARD_FILE, GUARD_SHA256); sizes.put(GUARD_FILE, GUARD_BYTES);
        for (var v : VISION.entrySet()) { sums.put("mmproj-" + v.getKey() + "-F16.gguf", v.getValue().sha256()); sizes.put("mmproj-" + v.getKey() + "-F16.gguf", v.getValue().bytes()); }
        for (var f : Embed.FILES.entrySet()) { sums.put(Embed.FOLDER + "/" + f.getKey(), f.getValue()); sizes.put(Embed.FOLDER + "/" + f.getKey(), Embed.SIZES.get(f.getKey())); }
    }

    static String sha256(Path p) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(p)) { byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) md.update(b, 0, n); }
        return HexFormat.of().formatHex(md.digest());
    }

    /** {@link #fetchChecked(String, Path, PrintStream)} with nothing said. */
    static void fetchChecked(String url, Path dest) throws Exception { fetchChecked(url, dest, null); }

    /**
     * Fetch {@code url} for {@code dest} and check it against its recorded size and sha256 BEFORE it is put in place: the download goes
     * to {@code <dest>.part}, a file that does not match is deleted and refused, and only one that matches is moved to {@code dest}. So no
     * file but the pinned one is ever at a pinned file's name. Until 0.8.4 the download was moved into place first and checked there: a
     * stop during the check (a minute for the 27B) left the other file under the model's name, and the next install took it for the model.
     * A download that fails leaves nothing. An unfinished one from an earlier try, left by a stop, cannot be continued (it may be of
     * other bytes): {@code out}, when given, says so in a line, and the download starts again from the beginning.
     */
    static void fetchChecked(String url, Path dest, PrintStream out) throws Exception {
        Path part = dest.resolveSibling(dest.getFileName() + ".part");
        if (out != null && Files.isRegularFile(part))
            out.println("  An unfinished download of " + dest.getFileName() + " from an earlier try is in " + dest.getParent() + ". It cannot be continued, so the download starts again from the beginning.");
        try { downloader.fetch(url, part); }
        catch (Exception e) { Files.deleteIfExists(part); throw e; }
        String key = dest.getParent() == null ? "" : dest.getParent().getFileName() + "/" + dest.getFileName();   // a model that is several files in a folder of its own
        if (!sums.containsKey(key) && !sizes.containsKey(key)) key = dest.getFileName().toString();
        String want = sums.get(key);   // null: a file without a recorded hash; the rows, their picture files and the pinned builds have one
        Long size = sizes.get(key);
        long got = Files.size(part);
        if (size != null && size > 0 && got != size) {
            Files.deleteIfExists(part);
            throw new IOException("the downloaded " + dest.getFileName() + " is " + String.format(Locale.ROOT, "%,d", got) + " bytes, not the " + String.format(Locale.ROOT, "%,d", size)
                    + " of the file this version installs; refusing to install it, and it was not kept\n  from " + url);
        }
        if (want != null) {
            String sha = sha256(part);
            if (!want.equalsIgnoreCase(sha)) { Files.deleteIfExists(part); throw new IOException("checksum mismatch for " + dest.getFileName() + "; refusing to install, and it was not kept\n  expected " + want + "\n  got      " + sha + "\n  from " + url); }
        }
        Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Fetch {@code url} for {@code dest} and verify an explicit expected byte size and SHA-256 before moving into place (unmeasured Hugging Face GGUFs). */
    static void fetchPinned(String url, Path dest, long expectedBytes, String expectedSha256, PrintStream out) throws Exception {
        if (expectedBytes <= 0 || expectedSha256 == null || !expectedSha256.matches("^[0-9a-fA-F]{64}$"))
            throw new IOException("refusing an unverified download for " + dest.getFileName());
        Path part = dest.resolveSibling(dest.getFileName() + ".part");
        if (out != null && Files.isRegularFile(part))
            out.println("  An unfinished download of " + dest.getFileName() + " from an earlier try is in " + dest.getParent() + ". Starting again from the beginning.");
        try { downloader.fetch(url, part); }
        catch (Exception e) { Files.deleteIfExists(part); throw e; }
        long got = Files.size(part);
        if (got != expectedBytes) {
            Files.deleteIfExists(part);
            throw new IOException("the downloaded " + dest.getFileName() + " is " + String.format(Locale.ROOT, "%,d", got) + " bytes, not the expected " + String.format(Locale.ROOT, "%,d", expectedBytes) + "; not kept\n  from " + url);
        }
        String sha = sha256(part);
        if (!expectedSha256.equalsIgnoreCase(sha)) {
            Files.deleteIfExists(part);
            throw new IOException("checksum mismatch for " + dest.getFileName() + "; not kept\n  expected " + expectedSha256 + "\n  got      " + sha + "\n  from " + url);
        }
        Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);
    }

    /** The size recorded for a download to {@code dest} ({@link #sizes}), by the same name {@link #fetchChecked} reads it by; 0 when none is. */
    static long recordedSize(Path dest) {
        Long n = dest.getParent() == null ? null : sizes.get(dest.getParent().getFileName() + "/" + dest.getFileName());
        if (n == null) n = sizes.get(dest.getFileName().toString());
        return n == null ? 0 : n;
    }

    /**
     * Why the file at a pinned file's name is not taken for it: it is there and its size is not the recorded one. Null when it is not
     * there, or is that size, or no size is recorded. The file is left as it is: it may be the person's own, or another program's in a
     * folder the two share, so it is said, not removed.
     */
    static String notThePinned(Path f) throws IOException {
        long bytes = recordedSize(f);
        if (bytes <= 0 || !Files.isRegularFile(f)) return null;
        long have = Files.size(f);
        if (have == bytes) return null;
        return f.getFileName() + " in " + f.getParent() + " is not the file this version installs: it is " + String.format(Locale.ROOT, "%,d", have) + " bytes, and that file is "
                + String.format(Locale.ROOT, "%,d", bytes) + ". It may be another upload under the same name, or a download that was stopped. It is left as it is. To install the measured model, "
                + "move it out of " + f.getParent() + " or delete it, then give the same command again; to run that file as your own model instead: researchzosho model install --file " + f;
    }

    /** The row for {@code gb} of memory for the model, or null when no measured model fits. */
    public static Row rowFor(double gb) { return rowFor(gb, ramGb()); }

    /**
     * The row a card of {@code gb} with nothing else on it is offered ({@link #choose} with {@code gb} free and no embeddings server beside
     * the model), as the row stands in {@link #ROWS}; null when no measured model fits. An install chooses from the card's free memory.
     */
    public static Row rowFor(double gb, double ram) {
        if (os == Os.macos) return rowBefore(gb, ram);   // a Mac's budget is always a share of its memory: the choice of before (budgetIsRamShare, which asks the machine)
        Fit f = choose(gb * 1024, ram, false, null);
        return f == null ? null : baseRow(f.row().name());
    }

    /** The row of {@link #ROWS} by its name; null for any other model (a file the person named). */
    static Row baseRow(String name) { for (Row r : ROWS) if (r.name().equals(name)) return r; return null; }

    /** The row as it runs at a measured setting: that setting's slots and batch, everything else the row's. */
    static Row at(Row r, Held h) { return new Row(r.name(), r.minGb(), r.hf(), r.revision(), r.file(), r.sha256(), r.bytes(), h.ctx(), h.parallel(), h.extra(r), r.moe()); }

    /** The measured setting {@code row} runs at (its slots and its batch); null when that setting was not measured, or the row was not. */
    static Held heldOf(Row row) {
        Sizes s = SIZES.get(row.name());
        Row base = baseRow(row.name());
        if (s == null || base == null) return null;
        for (Held h : s.settings()) if (h.ctx() == row.ctx() && h.parallel() == row.parallel() && h.extra(base).equals(row.extra())) return h;
        return null;
    }

    /**
     * A row at the setting a card was found to hold ({@link #choose}): {@code row} as it runs at {@code held}; whether its picture file is on
     * the card ({@code picturesOnCard}, false also for a row that has none); for the row with its experts in RAM, how many layers of them
     * are on the card; the flags that say where they go ({@code placement}: "" when everything is on the card, "--no-mmproj-offload" for the
     * picture reader in RAM, "--cpu-moe" or "--n-cpu-moe N" for the experts); the card memory it takes with the head room and what else
     * shares the card, and the card's free memory the choice was made in, in MiB; whether the embeddings server was counted beside it
     * ({@code embeds}: false when it gave way to the model, {@link #suggested}, or there is none to install); {@code asBefore}: chosen by the
     * rule before the sizes were measured, where the model's memory is a share of the computer's RAM ({@link #budgetIsRamShare}).
     */
    public record Fit(Row row, Held held, boolean picturesOnCard, int layersOnCard, String placement, double needMiB, double freeMiB, boolean embeds, boolean asBefore) {
        public Fit(Row row, Held held, boolean picturesOnCard, int layersOnCard, String placement, double needMiB, double freeMiB, boolean embeds) { this(row, held, picturesOnCard, layersOnCard, placement, needMiB, freeMiB, embeds, false); }
        /** Whether this is the row's largest measured setting with its picture file on the card (where it has one): all it was measured to do. */
        boolean largest() { return SIZES.get(row.name()).settings().get(0).equals(held) && (picturesOnCard || !VISION.containsKey(row.name())); }
    }

    /**
     * The choice for a card with {@code freeMiB} free (the memory free now, with what this program's own model server holds counted as
     * free: {@link #freeMiB}): the first row of {@link #ROWS}, in their order, at its largest measured setting that fits with its picture
     * file on the card, the embeddings server beside it when one will be installed ({@code embeds}: {@link #EMBED_GB}) and the gigabyte of
     * head room. When a row's smallest setting does not fit so, its picture reader in RAM is tried before the next row
     * (--no-mmproj-offload; only where it was measured: the smallest setting). The row with its experts in RAM keeps its own rule: its base
     * at the largest setting that fits, then its picture file and as many layers of experts as fit beside it ({@link #placeMoe}); it is
     * not for a Mac, whose memory is one pool, or a machine with less RAM than it needs. {@code only}: the one row to fit (a row the person
     * named), else every row. Null when nothing fits.
     */
    static Fit choose(double freeMiB, double ram, boolean embeds, Row only) { return choose(freeMiB, ram, embeds, only, os == Os.macos); }

    /**
     * {@code onePool}: the memory is a Mac's one pool, where the model with its experts in RAM is not offered (there is no RAM beside the
     * pool to put them in); false for a card's own memory, whatever system this program runs on (the models guide describes cards to a
     * reader on any machine, and must say the same on each).
     */
    static Fit choose(double freeMiB, double ram, boolean embeds, Row only, boolean onePool) {
        double also = embeds ? EMBED_GB * 1024 : 0;
        for (Row r : only == null ? ROWS : List.of(only)) {
            Sizes s = SIZES.get(r.name());
            if (s == null) continue;
            // Measured on Linux with CUDA (a desktop and a laptop, 2026-09-18/19). Under Vulkan, which is what Windows runs, the same model
            // with every expert in RAM loaded and answered (543 tokens a second read, 25 written, on the desktop card), and the Windows
            // Vulkan build ran a small experts model with --cpu-moe and --n-cpu-moe on an integrated AMD card. A Mac's memory is one
            // pool with no RAM to offload to, so it keeps its rows.
            if (r.moe() != null && (onePool || ram < r.moe().minRamGb())) continue;
            if (r.moe() != null) {
                for (Held h : s.offered()) if (h.withoutPicture() + also + HEAD_MIB <= freeMiB) return placeMoe(r, h, freeMiB, also);
                continue;
            }
            boolean pictures = VISION.containsKey(r.name());
            for (Held h : s.offered()) {
                int held = pictures ? h.withPicture() : h.withoutPicture();
                if (held >= 0 && held + also + HEAD_MIB <= freeMiB) return new Fit(at(r, h), h, pictures, 0, "", held + also + HEAD_MIB, freeMiB, embeds);
            }
            Held least = s.offered().get(s.offered().size() - 1);
            if (pictures && least.withoutPicture() >= 0 && least.withoutPicture() + also + HEAD_MIB <= freeMiB)
                return new Fit(at(r, least), least, false, 0, "--no-mmproj-offload", least.withoutPicture() + also + HEAD_MIB, freeMiB, embeds);
        }
        return null;
    }

    /**
     * The row with its experts in RAM at its setting {@code h}, on a card with {@code freeMiB} free and {@code also} on it beside it: its
     * base, the head room, then its picture file and as many layers of experts as fit ({@link Sizes#layerMiB} each); when not one layer
     * fits beside the picture file, every expert and the picture reader stay in RAM (the first real install left 0.6 GB of an 8 GB card
     * free before the picture file was counted). A base that does not fit at all puts everything in RAM as well.
     */
    static Fit placeMoe(Row r, Held h, double freeMiB, double also) {
        Sizes s = SIZES.get(r.name());
        boolean pictures = VISION.containsKey(r.name());
        double room = freeMiB - h.withoutPicture() - also - HEAD_MIB;
        int layers = (int) Math.min(r.moe().layers(), Math.floor(Math.max(0, room - (pictures ? s.pictureMiB() : 0)) / s.layerMiB()));
        if (layers <= 0) return new Fit(at(r, h), h, false, 0, "--cpu-moe" + (pictures ? " --no-mmproj-offload" : ""), h.withoutPicture() + also + HEAD_MIB, freeMiB, also > 0);
        int inRam = r.moe().layers() - layers;
        return new Fit(at(r, h), h, pictures, layers, inRam == 0 ? "" : "--n-cpu-moe " + inRam, h.withoutPicture() + also + HEAD_MIB + (pictures ? s.pictureMiB() : 0) + (double) layers * s.layerMiB(), freeMiB, also > 0);
    }

    static final double VISION_GB = 1.0, EMBED_GB = 1.3;
    /**
     * What the guard holds of the card: measured with llama.cpp b12679 at its {@link #GUARD_CTX} and {@link #GUARD_PARALLEL}, 2,290 MiB on a
     * 48 GB card (2026-12-03; 2,133 MiB on a 16 GB card the same day), rounded up as before.
     */
    static final double GUARD_GB = 2.3;

    /**
     * Whether the guard has room beside the model at the setting the card was found to hold ({@code f}): what is left of the card's free
     * memory beside the model, its picture file where that is on the card, the embeddings server and the head room. It never makes the
     * model take a smaller setting (the setting is chosen without it), and the picture reader is not moved to RAM for it. A model with its
     * experts in RAM gets it only when it takes no layer of its experts off the card: every layer is on the card and the guard fits beside.
     * The processor is never used for it: no timing of the guard on a processor exists, and the seam for one is {@link #guardOn}.
     */
    static boolean guardFits(Fit f) {
        if (f.asBefore()) return guardFitsBefore(f.row(), f.freeMiB() / 1024);
        double left = f.freeMiB() - f.needMiB();
        if (f.row().moe() != null) return os != Os.macos && f.layersOnCard() == f.row().moe().layers() && left >= GUARD_GB * 1024;
        return left >= GUARD_GB * 1024;
    }

    /**
     * {@link #guardFits} for {@code row} at its own setting on a card of {@code budgetGb} free, with the embeddings server beside it and
     * its picture file on the card. A model the person named has no measured size: it is given the guard, and the proof that both answer
     * at once decides ({@link #proveGuard}).
     */
    static boolean guardFits(Row row, double budgetGb) {
        Fit f = fitAt(row, budgetGb * 1024, EMBED_GB * 1024, true);
        if (f != null) return guardFits(f);
        return heldOf(row) == null && budgetGb - row.minGb() >= GUARD_GB;
    }

    /**
     * {@code row} at its own setting on a card with {@code freeMiB} free and {@code also} beside it, its picture file on the card or not
     * ({@code picturesOnCard}); null when that setting was not measured. For the row with its experts in RAM the placement is worked out
     * as an install works it out ({@link #placeMoe}).
     */
    static Fit fitAt(Row row, double freeMiB, double also, boolean picturesOnCard) {
        Held h = heldOf(row);
        if (h == null) return null;
        if (row.moe() != null) return placeMoe(row, h, freeMiB, also);
        boolean pictures = picturesOnCard && VISION.containsKey(row.name());
        int held = pictures ? h.withPicture() : h.withoutPicture();
        if (held < 0) held = h.withPicture();
        return new Fit(row, h, pictures, 0, pictures || !VISION.containsKey(row.name()) ? "" : "--no-mmproj-offload", held + also + HEAD_MIB, freeMiB, also > 0);
    }

    /**
     * Where the guard runs for an install on {@code row} at its own setting: "card" when it has room there ({@link #guardFits}) in the card's
     * free memory now ({@link #freeMiB}), else null for none. The one place a later release would answer "processor" for a machine where a
     * timing shows the guard answers in time there.
     */
    static String guardOn(Row row) { return guardOn(row, true); }

    /** The same, with the model's picture reader on the card or in RAM ({@code picturesOnCard}) as its install put it. */
    static String guardOn(Row row, boolean picturesOnCard) { return guardOn(row, picturesOnCard, "all"); }

    /** The same on the card `--gpu` names ({@code gpus}, {@link #card}). */
    static String guardOn(Row row, boolean picturesOnCard, String gpus) {
        if (row == null) return null;
        if (budgetIsRamShare()) return guardFitsBefore(row, budgetGb()) ? "card" : null;
        Fit f = fitAt(row, freeMiB(gpus), embedTagFor(os) != null ? EMBED_GB * 1024 : 0, picturesOnCard);
        if (f == null) return guardFits(row, budgetGb(gpus)) ? "card" : null;
        return guardFits(f) ? "card" : null;
    }

    /** The slot an earlier release wrote for these rows ({@code ctx/parallel}): an install still on it is moved to the row's ({@link #slotRule}). */
    static final Map<String, String> SLOTS_BEFORE = Map.of("gpt-oss-20b", "32768/2", "qwen3.5-9b", "16384/1", "gemma-4-e4b", "16384/1");

    /** Where the experts go, for a card with this much free memory: all in RAM, the first N layers in RAM, or "" when everything fits or the memory is unified. */
    static String moeArgs(Row row, double freeGb) { return moeArgs(row, freeGb, 0); }

    /**
     * {@code alsoOnCardGb}: what else this install puts on the same card — the file that reads pictures, the embeddings server. On an 8 GB
     * laptop card they left 0.6 GB free before this counted them. The base is the measured one at the row's own setting ({@link #SIZES}).
     */
    static String moeArgs(Row row, double freeGb, double alsoOnCardGb) {
        if (row.moe() == null || os == Os.macos) return "";
        Moe m = row.moe();
        Held h = heldOf(row);
        double base = h != null ? h.withoutPicture() : m.baseGb() * 1024;
        int onCard = (int) Math.floor(Math.max(0, freeGb * 1024 - base - alsoOnCardGb * 1024 - HEAD_MIB) / (m.gbPerLayer() * 1024));   // a gigabyte of head room: a desktop draws on the same card
        int inRam = Math.max(0, m.layers() - onCard);
        return inRam >= m.layers() ? "--cpu-moe" : inRam == 0 ? "" : "--n-cpu-moe " + inRam;
    }

    /**
     * Where the kernel says which cores of a hybrid processor are which: {@code cpu_core/cpus} lists the logical CPUs of the performance
     * cores ("0-5"), {@code cpu_atom/cpus} those of the efficiency cores ("6-13"; a processor with low-power cores as well lists them in
     * {@code cpu_lowpower/cpus}). A processor of one kind has none of them. Read under the folder the test task names in
     * {@code researchzosho.sys}, as {@link Gpu}'s readers are, so that no test reads the machine it runs on; a test points it at a stand-in.
     */
    static volatile Path SYS_CPU = Path.of(System.getProperty("researchzosho.sys", "/sys")).resolve("devices");

    /**
     * Where the kernel does not say which cores are which, a core counts as fast when its top frequency is at least this share of the
     * fastest core's. Two hybrid processors were measured with the experts in RAM, and on both the slower cores held the writing back: an
     * earlier laptop's efficiency cores at 79 % of the performance cores' top frequency halved it, and on 2026-12-04 a processor's at 86 %
     * (4.4 GHz beside 5.1) made it 10 tokens a second where its six performance cores alone wrote 26. The share was 85 % until then, which
     * took the second one's efficiency cores; at 90 % neither measured processor's slower cores count. The kernel's own list decides on
     * both today; the share is for a processor the kernel lists no kinds for (one of a single kind, whose cores all count, or a hybrid
     * processor of another maker, or an older kernel).
     */
    static final double FAST_SHARE = 0.90;

    /**
     * The cores to run on, one logical CPU for each fast physical core. With experts in RAM the CPU does real work, and the wrong count
     * is expensive: sixteen threads on eight cores wrote 7 tokens a second where eight wrote 34, and a laptop's efficiency cores halved it.
     * Linux reads the core map (lscpu) and takes the cores of the kernel's list of performance cores ({@link #SYS_CPU}), or where the kernel
     * lists no kinds, the cores whose top frequency is near the fastest's ({@link #FAST_SHARE}); macOS asks for its performance cores
     * (hw.perflevel0); Windows counts the physical cores, of every kind: the count it asks for (Win32_Processor's NumberOfCores) does not tell
     * the kinds apart. Empty when the core map cannot be read: llama.cpp then chooses its threads itself, as it always did then.
     */
    static List<Integer> fastCores() {
        try {
            if (os == Os.linux) {
                Map<String, double[]> byCore = coreMap();
                Set<Integer> performance = cpuList(SYS_CPU.resolve("cpu_core").resolve("cpus"));
                if (performance != null) {
                    List<Integer> out = new ArrayList<>();
                    for (double[] v : byCore.values()) if (performance.contains((int) v[0])) out.add((int) v[0]);
                    if (!out.isEmpty()) return out;
                }
                return byFrequency(byCore, FAST_SHARE);
            }
            Result r = os == Os.macos ? runner.run(List.of("sh", "-c", "sysctl -n hw.perflevel0.physicalcpu 2>/dev/null || sysctl -n hw.physicalcpu"))
                    : runner.run(List.of("powershell", "-NoProfile", "-Command", "(Get-CimInstance Win32_Processor | Measure-Object -Property NumberOfCores -Sum).Sum"));
            int n = Integer.parseInt(r.out().strip().split("\\R")[0].strip());
            List<Integer> out = new ArrayList<>();
            for (int i = 0; i < n; i++) out.add(i);
            return out;
        } catch (Exception e) { return List.of(); }
    }

    /** The machine's cores as lscpu maps them (Linux), in its order: each physical core → {its first logical CPU, its top frequency in MHz, 0 when not given}. */
    static Map<String, double[]> coreMap() throws Exception {
        Result r = runner.run(List.of("lscpu", "-p=CPU,CORE,MAXMHZ"));
        Map<String, double[]> byCore = new LinkedHashMap<>();
        for (String line : r.out().split("\\R")) {
            if (line.startsWith("#") || line.isBlank()) continue;
            String[] f = line.split(",");
            if (f.length < 2) continue;
            double mhz = f.length > 2 && !f[2].isBlank() ? Double.parseDouble(f[2]) : 0;
            byCore.putIfAbsent(f[1], new double[]{Double.parseDouble(f[0]), mhz});
        }
        return byCore;
    }

    /** The first logical CPU of each core whose top frequency is at least {@code share} of the fastest's; every core when no frequency is given. */
    static List<Integer> byFrequency(Map<String, double[]> byCore, double share) {
        double top = byCore.values().stream().mapToDouble(v -> v[1]).max().orElse(0);
        List<Integer> out = new ArrayList<>();
        for (double[] v : byCore.values()) if (top == 0 || v[1] >= top * share) out.add((int) v[0]);
        return out;
    }

    /** A list of logical CPUs as the kernel writes it ("0-5", "0,2,4-7") as numbers; null when the file is not there or not such a list. */
    static Set<Integer> cpuList(Path file) {
        try {
            if (!Files.isRegularFile(file)) return null;
            String t = Files.readString(file, StandardCharsets.US_ASCII).strip();
            if (!t.matches("\\d+(-\\d+)?(,\\d+(-\\d+)?)*")) return null;
            Set<Integer> out = new HashSet<>();
            for (String part : t.split(",")) {
                String[] ends = part.split("-");
                int from = Integer.parseInt(ends[0]), to = Integer.parseInt(ends[ends.length - 1]);
                for (int i = from; i <= to; i++) out.add(i);
            }
            return out;
        } catch (IOException | RuntimeException e) { return null; }
    }

    /**
     * Memory free on the GPU now, in GB, for placing the experts: an NVIDIA card's as nvidia-smi reads it; an AMD GPU's whole
     * allotment, because what a stopped container held still counts as used for a while and the allotment is the model's;
     * the whole budget when nothing can be read.
     */
    static double gpuFreeGb() {
        if (gpu().kind() == Gpu.Kind.nvidia) {
            try {
                Result r = runner.run(List.of("nvidia-smi", "--query-gpu=memory.free", "--format=csv,noheader,nounits"));
                if (r.code() == 0) return Double.parseDouble(r.out().strip().split("\\R")[0].strip()) / 1024.0;
            } catch (Exception ignored) { }
        }
        return budgetGb();
    }

    /** The same for the card `--gpu` names ({@code gpus}, {@link #card}); for none named, as above. */
    static double gpuFreeGb(String gpus) {
        Card named = card(gpus);
        return named != null ? named.freeMiB() / 1024.0 : gpuFreeGb();
    }

    /** The flags an experts-in-RAM row adds: where the experts go, and the threads. "" for a dense row, which runs as it always did. */
    static String moeAndThreads(Row row) { return moeAndThreads(row, null); }

    /**
     * The same, where the install chose the flags ({@code placement}, from {@link Fit#placement}: where the experts and the picture reader
     * go, for a dense row too); null works them out now from the card as it is, as every release did.
     */
    static String moeAndThreads(Row row, String placement) { return moeAndThreads(row, placement, "all"); }

    /** The same on the card `--gpu` names ({@code gpus}, {@link #card}), when the flags are worked out now. */
    static String moeAndThreads(Row row, String placement, String gpus) {
        List<Integer> cores = row.moe() == null ? List.of() : fastCores();
        String threads = cores.isEmpty() ? "" : " -t " + cores.size() + " -tb " + cores.size();
        if (placement != null) return (placement.isEmpty() ? "" : " " + placement) + threads;
        if (row.moe() == null) return "";
        if (budgetIsRamShare()) { String before = placementBefore(row); return (before.isEmpty() ? "" : " " + before) + threads; }
        Sizes s = SIZES.get(row.name());
        double picture = VISION.containsKey(row.name()) ? (s != null ? s.pictureMiB() / 1024.0 : VISION_GB) : 0;   // its picture file's measured share
        double also = picture + (embedTagFor(os) != null && os == Os.linux ? EMBED_GB : 0) + (guardOn(row, true, gpus) != null ? GUARD_GB : 0);   // the guard beside it, when it has room
        String moe = moeArgs(row, os == Os.macos ? 0 : freeMiB(gpus) / 1024, also);
        // a card too small for even one layer of experts is too small for the picture reader as well: it runs from RAM (slower pictures, 0.9 GB back)
        String pictures = moe.equals("--cpu-moe") && VISION.containsKey(row.name()) ? " --no-mmproj-offload" : "";
        return (moe.isEmpty() ? "" : " " + moe) + pictures + threads;
    }

    /**
     * The card memory free for a choice now, in MiB: on an NVIDIA card what nvidia-smi says is free, with what this program's own model
     * server holds on it counted as free ({@link #ownHeldMiB}), so that `model install` given again does not choose smaller because its own
     * model is loaded; elsewhere, or when nothing can be read, the whole budget ({@link #budgetGb}), as {@link #gpuFreeGb} has it. The free
     * memory is the first card's that nvidia-smi lists (as it always was read); {@link #freeMiB(String)} reads the card `--gpu` names.
     */
    static double freeMiB() { return freeMiB("all"); }

    /**
     * The same for the card `--gpu` names ({@code gpus}: its index or its identifier, {@link #card}), with what this program's own model server
     * holds on that card counted as free. Until 2026-12-04 the first card's was read whatever card was named, and `model install --gpu 2` sized
     * the model by card 0. For none named ("all"), or a name nvidia-smi does not list, as {@link #freeMiB()} reads it.
     */
    static double freeMiB(String gpus) {
        // Windows chose by the card's whole memory before the sizes were measured, and keeps it: what its own llama-server holds there
        // cannot be told apart (its proxy starts it as a plain program, and nvidia-smi gives no memory for a process under Windows' display
        // driver), so a model of its own that is loaded never makes an install given again choose smaller
        if (os == Os.windows) { double card = cardMiB(); return card > 0 ? card : budgetGb() * 1024; }
        if (gpu().kind() == Gpu.Kind.nvidia) {
            Card named = card(gpus);
            if (named != null) return named.freeMiB() + ownHeldMiB(named);
            try {
                Result r = runner.run(List.of("nvidia-smi", "--query-gpu=memory.free", "--format=csv,noheader,nounits"));
                if (r.code() == 0) return Double.parseDouble(r.out().strip().split("\\R")[0].strip()) + ownHeldMiB();
            } catch (Exception ignored) { }
        }
        return budgetGb() * 1024;
    }

    /**
     * What this program's own model server holds of an NVIDIA card now, in MiB (Linux): the memory of the processes of its three containers
     * (the model, the embeddings server, the guard), each the container's first process (docker inspect), as nvidia-smi lists them. 0 when
     * none runs or nothing can be read. Another program's model server is not counted: what it holds is not free.
     */
    static double ownHeldMiB() { return ownHeldMiB(null); }

    /** The same on one card ({@code on}, by its identifier); on every card when it is null. */
    static double ownHeldMiB(Card on) {
        if (os != Os.linux) return 0;
        try {
            Set<String> pids = new HashSet<>();
            for (String c : List.of(CONTAINER, EMBED_CONTAINER, GUARD_CONTAINER)) {
                Result r = runner.run(List.of("docker", "inspect", "-f", "{{.State.Pid}}", c));
                String pid = r.code() == 0 ? r.out().strip() : "";
                if (pid.matches("[1-9]\\d*")) pids.add(pid);
            }
            if (pids.isEmpty()) return 0;
            Result apps = runner.run(List.of("nvidia-smi", on == null ? "--query-compute-apps=pid,used_memory" : "--query-compute-apps=gpu_uuid,pid,used_memory", "--format=csv,noheader,nounits"));
            if (apps.code() != 0) return 0;
            double held = 0;
            for (String line : apps.out().split("\\R")) {
                List<String> f = new ArrayList<>(List.of(line.split(",")));
                if (on != null && (f.size() != 3 || !f.remove(0).strip().equalsIgnoreCase(on.uuid()))) continue;   // another card's process
                if (f.size() == 2 && pids.contains(f.get(0).strip()) && f.get(1).strip().matches("\\d+")) held += Double.parseDouble(f.get(1).strip());
            }
            return held;
        } catch (Exception e) { return 0; }
    }

    /**
     * One NVIDIA card as nvidia-smi lists it: its index and its identifier (either is what `--gpu` takes, as Docker's {@code --gpus device=}
     * does), its name, its whole memory and what is free of it now, in MiB.
     */
    record Card(String index, String uuid, String name, double totalMiB, double freeMiB) {
        /** Whether {@code named} (an index, or an identifier in any case) is this card. */
        boolean is(String named) { String n = named.strip(); return n.equals(index) || n.equalsIgnoreCase(uuid); }
    }

    /** Every NVIDIA card nvidia-smi lists, in its order; empty when it lists none or cannot be asked (a line that is not a card is not one). */
    static List<Card> cards() {
        try {
            Result r = runner.run(List.of("nvidia-smi", "--query-gpu=index,uuid,memory.total,memory.free,name", "--format=csv,noheader,nounits"));
            if (r.code() != 0) return List.of();
            List<Card> out = new ArrayList<>();
            for (String line : r.out().split("\\R")) {
                String[] f = line.split(",", 5);
                if (f.length < 5 || !f[0].strip().matches("\\d+") || !f[2].strip().matches("\\d+") || !f[3].strip().matches("\\d+")) continue;
                out.add(new Card(f[0].strip(), f[1].strip(), f[4].strip(), Double.parseDouble(f[2].strip()), Double.parseDouble(f[3].strip())));
            }
            return out;
        } catch (Exception e) { return List.of(); }
    }

    /** Whether `--gpu` named one card ({@code gpus}); "all", the default, names none: the container sees every card. */
    static boolean namesACard(String gpus) { return gpus != null && !gpus.isBlank() && !gpus.strip().equals("all"); }

    /**
     * The NVIDIA card `--gpu` names ({@code gpus}) on Linux, where the name goes to Docker's {@code --gpus device=}; null when none is named,
     * on another system, and for a name nvidia-smi does not list (an install refuses that one before anything: {@link #cardMissing}).
     */
    static Card card(String gpus) {
        if (os != Os.linux || !namesACard(gpus)) return null;
        for (Card c : cards()) if (c.is(gpus)) return c;
        return null;
    }

    /**
     * What an install says when `--gpu` names a card nvidia-smi does not list, in words that follow "The model could not be set up: ";
     * null when it names none, names cards nvidia-smi lists (a list of several, "0,1", which Docker takes too, is read as before: by the
     * first card), or nvidia-smi lists none (an AMD or Intel GPU, which Docker is given by its number as before).
     */
    static String cardMissing(String gpus) {
        if (os != Os.linux || !namesACard(gpus)) return null;
        List<Card> listed = cards();
        String missing = null;
        for (String one : gpus.split(",")) if (missing == null && listed.stream().noneMatch(c -> c.is(one))) missing = one.strip();
        if (listed.isEmpty() || missing == null) return null;
        List<String> each = listed.stream().map(c -> "card " + c.index() + " (" + c.name() + ", " + gb(Math.round(c.totalMiB() / 1024.0)) + " GB)").toList();
        String all = each.size() == 1 ? each.get(0) : String.join(", ", each.subList(0, each.size() - 1)) + " and " + each.get(each.size() - 1);
        return "this machine has no graphics card " + missing + ", which --gpu names. Its cards, as nvidia-smi lists them: " + all
                + ". Nothing was set up. To set the model up on one of them: researchzosho model install --gpu <its number>";
    }

    /**
     * The card's whole memory in MiB, as nvidia-smi gives it for the largest NVIDIA card (Linux, Windows); an AMD or Intel GPU's allotment;
     * -1 where there is no such limit to know (a Mac's one pool of memory).
     */
    static double cardMiB() { return cardMiB("all"); }

    /** The same for the card `--gpu` names ({@code gpus}, {@link #card}); for none named, as above. */
    static double cardMiB(String gpus) {
        if (os == Os.macos) return -1;
        Card named = card(gpus);
        if (named != null) return named.totalMiB();
        try {
            Result r = runner.run(List.of("nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"));
            double best = -1;
            if (r.code() == 0) for (String line : r.out().split("\\R")) {
                int comma = line.lastIndexOf(',');
                String mem = comma < 0 ? "" : line.substring(comma + 1).strip();
                if (mem.matches("\\d+")) best = Math.max(best, Double.parseDouble(mem));
            }
            if (best > 0) return best;
        } catch (Exception ignored) { }
        Gpu g = os == Os.linux ? gpu() : Gpu.NONE;
        double gb = g.integrated() ? integratedGb(g, ramGb()) : g.gb();   // graphics in the processor: what they may take, not the half gigabyte set aside
        return gb > 0 ? gb * 1024 : -1;
    }

    // ---- seams ----

    public interface Runner { Result run(List<String> cmd) throws Exception; }
    public record Result(int code, String out) { }
    /** Fetch {@code url} to {@code dest}, showing progress to the person; throws on failure. */
    public interface Downloader { void fetch(String url, Path dest) throws Exception; }

    public static Os os = Os.detect();
    /**
     * Start something that keeps running (the Windows proxy through its start script) without holding its output pipe:
     * a child that inherits our stdout would keep a runner's read open forever. Nothing is read; failure to spawn is the
     * only error.
     */
    public interface Detacher { void start(List<String> cmd) throws Exception; }
    public static Detacher detach = cmd -> {
        Process p = new ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectInput(ProcessBuilder.Redirect.from(new File(os == Os.windows ? "NUL" : "/dev/null"))).start();
        p.waitFor(10, TimeUnit.SECONDS);   // the starter itself returns at once; the proxy it launched lives on
    };
    /** How long one command may take before it is killed: a docker CLI whose daemon is not running can wait forever (macOS, 2026-09-15). */
    static final int COMMAND_SECONDS = 120;
    static final Runner REAL_RUNNER = cmd -> {
        Path out = Files.createTempFile("researchzosho-cmd", ".out");
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            if (!p.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS)) { p.destroyForcibly(); return new Result(-1, cmd.get(0) + " gave no answer in " + COMMAND_SECONDS + " s and was stopped"); }
            return new Result(p.exitValue(), Files.readString(out, StandardCharsets.UTF_8));
        } finally { Files.deleteIfExists(out); }
    };
    public static Runner runner = REAL_RUNNER;
    /**
     * An image of several gigabytes fetched, which takes as long as it takes. Docker's own lines never reach the terminal: they came out,
     * hundreds of them, between the program's sentences (2026-12-03). On a terminal one line of the program's own, kept in place, says
     * how much has come ("0.3 / 0.5 GB", from the sizes Docker gives; nothing until it gives one); elsewhere nothing. The result's words
     * are Docker's last line that is not its progress: its error, when it failed. Where a test stands in for the machine, the test's
     * runner answers for it.
     */
    static Result pull(String image) throws Exception {
        if (runner != REAL_RUNNER) return runner.run(List.of("docker", "pull", image));
        Process p = dockerPull(image).start();
        Pulled seen = new Pulled();
        Progress line = new Progress(System.out, System.console() != null);
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String l; (l = in.readLine()) != null; ) {
                seen.read(l);
                line.show(seen.said());
            }
        }
        int code = p.waitFor();
        line.end();
        return new Result(code, seen.last());
    }

    /** The docker pull of an image: its lines, progress and error alike, come back to the program and never go to the terminal. */
    static ProcessBuilder dockerPull(String image) {
        return new ProcessBuilder("docker", "pull", image).redirectErrorStream(true);
    }

    /**
     * What Docker's pull has said so far, read line by line as it writes them where no terminal is: "<layer>: Downloading [==>  ]
     * 2.692MB/224.9MB", "<layer>: Download complete", "<layer>: Already exists" (nothing to fetch), and its own lines and its error.
     */
    static final class Pulled {
        private static final Pattern LAYER = Pattern.compile("^([0-9a-f]{12}): (.*)$"), BYTES = Pattern.compile("([\\d.]+)\\s*([kMGT]?B)\\s*/\\s*([\\d.]+)\\s*([kMGT]?B)");
        private final Map<String, long[]> layers = new LinkedHashMap<>();   // layer → {come, whole}, of the ones Docker downloads
        private String last = "";

        void read(String line) {
            Matcher m = LAYER.matcher(line.strip());
            if (!m.matches()) {
                String t = line.strip();
                if (!t.isEmpty() && !t.startsWith("Digest:") && !t.startsWith("Status:") && !t.contains(": Pulling from ")) last = t;
                return;
            }
            String status = m.group(2);
            Matcher b = BYTES.matcher(status);
            if (status.startsWith("Downloading") && b.find()) layers.put(m.group(1), new long[]{bytes(b.group(1), b.group(2)), bytes(b.group(3), b.group(4))});
            else if (status.startsWith("Download complete") || status.startsWith("Verifying") || status.startsWith("Extracting") || status.startsWith("Pull complete")) {
                long[] l = layers.get(m.group(1));
                if (l != null) l[0] = l[1];
            }
        }

        /** How much has come of what Docker downloads, "0.3 / 0.5 GB"; null before it gave a size, and for a pull too small to count ({@link #progressSaid}). */
        String said() {
            long come = 0, whole = 0;
            for (long[] l : layers.values()) { come += l[0]; whole += l[1]; }
            return whole <= 0 ? null : progressSaid(come, whole);
        }

        /** Docker's last line that is not its progress: its error when the pull failed. */
        String last() { return last; }

        static long bytes(String n, String unit) {
            double v = Double.parseDouble(n);
            return (long) (v * switch (unit) { case "kB" -> 1e3; case "MB" -> 1e6; case "GB" -> 1e9; case "TB" -> 1e12; default -> 1; });
        }
    }
    /**
     * The machine's curl, writing to the path it is given ({@link #fetchChecked} gives it {@code <file>.part} and moves the file once it is
     * checked). Curl itself says nothing but its error: its own progress bars came out between the program's sentences (2026-12-03). On a
     * terminal one line of the program's own, kept in place, says how much has come ("0.3 / 0.8 GB"); elsewhere nothing.
     */
    public static Downloader downloader = (url, dest) -> {
        Process p = curl(url, dest).start();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        Thread reading = Thread.ofVirtual().start(() -> { try { p.getInputStream().transferTo(said); } catch (IOException ignored) { } });
        Progress line = new Progress(System.out, System.console() != null);
        long whole = recordedSize(dest.resolveSibling(dest.getFileName().toString().replaceFirst("\\.part$", "")));
        while (!p.waitFor(1, TimeUnit.SECONDS)) if (Files.exists(dest)) line.show(progressSaid(Files.size(dest), whole));
        reading.join();
        line.end();
        if (p.exitValue() != 0) throw new IOException("download failed: " + url + (said.size() == 0 ? "" : " (" + firstLine(said.toString(StandardCharsets.UTF_8)) + ")"));
    };

    /** The curl of a download: silent but for its error, which comes back to the program and never goes to the terminal. */
    static ProcessBuilder curl(String url, Path dest) {
        return new ProcessBuilder(os == Os.windows ? "curl.exe" : "curl", "-fsSL", "-o", dest.toString(), reach.apply(url)).redirectErrorStream(true);
    }

    /**
     * What the line kept in place says of a download: {@link #comeSaid}, or null (nothing shown) for one too small to count in tenths of a
     * gigabyte (under 0.1 GB in all), and for one whose whole size is not known until 0.1 GB of it has come. Without this a small download
     * (llama-swap, 2026-12-03) left "0.0 GB" behind on a line of its own.
     */
    static String progressSaid(long got, long whole) {
        return (whole > 0 ? whole : got) < 100_000_000L ? null : comeSaid(got, whole);
    }

    /**
     * The one line of the program's own that a download keeps in place on a terminal (nothing elsewhere): each state written over the last
     * with a carriage return, padded to clear a longer one, and at the end the line cleared, so that its last state is nothing and the next
     * sentence starts on an empty line. A download that showed nothing writes nothing at all, not even the clearing.
     */
    static final class Progress {
        private final PrintStream to;
        private final boolean shown;
        private int width;   // the longest state written on the line, 0 while nothing is

        Progress(PrintStream to, boolean shown) { this.to = to; this.shown = shown; }

        void show(String said) {
            if (!shown || said == null) return;
            String now = "  " + said;
            to.print("\r" + now + " ".repeat(Math.max(0, width - now.length())));
            to.flush();
            width = Math.max(width, now.length());
        }

        void end() {
            if (width == 0) return;
            to.print("\r" + " ".repeat(width) + "\r");
            to.flush();
            width = 0;
        }
    }

    /** How much of a download has come, in gigabytes: "0.3 / 0.8 GB", or "0.3 GB" when its whole size is not recorded. */
    static String comeSaid(long got, long whole) {
        String g = String.format(Locale.ROOT, "%.1f", got / 1e9);
        return whole <= 0 ? g + " GB" : g + " / " + String.format(Locale.ROOT, "%.1f", whole / 1e9) + " GB";
    }
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient PROBE_HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build());

    /**
     * What the proxy at {@code base} has loaded now: llama-swap's /running, as it answers (an answer with no body as its status, "HTTP
     * 404", so that a server that answered is told from one that did not); "" when nothing answers. A seam: the test suite reads no proxy
     * of the machine.
     */
    public static Function<String, String> loaded = ModelServer::runningAt;

    /** The reading {@link #loaded} makes unless a test stands in for it: one GET of /running, which starts nothing. */
    static String runningAt(String base) {
        try {
            HttpResponse<String> r = PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/running")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return r.body().isEmpty() && r.statusCode() != 200 ? "HTTP " + r.statusCode() : r.body();
        } catch (Exception e) { return ""; }
    }

    /**
     * The idle minutes this machine's own model server gives the embeddings server beside the model: the {@code ttl} of its entry
     * {@value #EMBED_NAME} in the config `model install` wrote, in minutes; -1 when there is no such config or entry.
     */
    static int embedIdleOfInstall() {
        try {
            Matcher et = Pattern.compile("(?m)^  \"" + EMBED_NAME + "\":\\n(?:    .*\\n)*?    ttl: (\\d+)$").matcher(Files.readString(dir().resolve("config.yaml"), StandardCharsets.UTF_8));
            return et.find() ? Integer.parseInt(et.group(1)) / 60 : -1;
        } catch (IOException | RuntimeException e) { return -1; }
    }

    /** Whether a proxy answers at {@code base}: llama-swap's /health says OK; any other server's model list will do. */
    public static Predicate<String> health = base -> {
        try {
            HttpClient c = PROBE_HTTP;
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(base + "/health")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) return true;
            r = c.send(HttpRequest.newBuilder(URI.create(base + "/v1/models")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200;
        } catch (Exception e) { return false; }
    };

    /** The ports another program's model server usually listens on: Wyrdsekai's drive, llama.cpp, vLLM, Ollama, LM Studio. */
    static final List<Integer> SHARED_PORTS = List.of(8200, 8080, 8000, 11434, 1234);

    /** What a server serves: the names its /v1/models lists, and the file llama.cpp's /props says it loaded (a server started with --alias lists only the alias). */
    public record Served(List<String> ids, String file) { }

    /** What the server at {@code base} serves; null when nothing answers there. */
    public static Function<String, Served> servedAt = base -> {
        try {
            HttpResponse<String> r = PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/models")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return null;
            List<String> ids = new ArrayList<>();
            for (JsonNode m : JSON.readTree(r.body()).path("data")) if (m.hasNonNull("id")) ids.add(m.get("id").asText());
            String file = null;
            try {
                HttpResponse<String> p = PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/props")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (p.statusCode() == 200) file = JSON.readTree(p.body()).path("model_path").asText(null);
            } catch (Exception ignored) { }
            return new Served(ids, file);
        } catch (Exception e) { return null; }
    };

    /** A server another program runs on this machine that serves one of the measured models: its address, the name to ask it for, the row. */
    record Shared(String base, String model, Row row) { }

    /** The shared server with the best measured model on the usual ports (the rows are in order, best first), or null. */
    static Shared shared() {
        Shared best = null;
        for (int port : SHARED_PORTS) {
            String base = "http://127.0.0.1:" + port;
            Served s = servedAt.apply(base);
            if (s == null) continue;
            List<Shared> here = new ArrayList<>();
            for (String id : s.ids()) { Row r = rowServed(id); if (r != null) here.add(new Shared(base, id, r)); }
            if (here.isEmpty() && s.file() != null && s.ids().size() == 1) {
                Row r = rowServed(s.file().substring(Math.max(s.file().lastIndexOf('/'), s.file().lastIndexOf('\\')) + 1));
                if (r != null) here.add(new Shared(base, s.ids().get(0), r));
            }
            for (Shared h : here) if (best == null || ROWS.indexOf(h.row()) < ROWS.indexOf(best.row())) best = h;
        }
        return best;
    }

    /** The measured row a served model is, by the letters and digits of its name or file ("Qwen3.6-35B-A3B-UD-Q4_K_M.gguf", "qwen3.6:35b-a3b"); null for any other model. */
    static Row rowServed(String name) {
        String s = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        for (Row r : ROWS) if (s.contains(r.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""))) return r;
        return null;
    }

    // ---- what this machine is ----

    public static Path dir() { return Config.home().resolve("model"); }
    public static Path modelsDir() { return Path.of(System.getProperty("user.home")).resolve("models"); }
    static String home() { return System.getProperty("user.home"); }

    /** The largest NVIDIA card's memory in GB, rounded; 0 when nvidia-smi does not name a card with a memory size (a stub that prints a sentence and exits 0 is not a card). */
    static double nvidiaGb() { Gpu g = Gpu.nvidia(runner); return g == null ? 0 : g.gb(); }

    /** The GPU this Linux machine has, as the kernel tells it. */
    static Gpu gpu() { return Gpu.detect(runner); }

    /** The machine's RAM in GB, 0 when unknown. */
    static double ramGb() {
        try {
            Result r = switch (os) {
                case macos -> runner.run(List.of("sysctl", "-n", "hw.memsize"));
                case windows -> runner.run(List.of("powershell", "-NoProfile", "-Command", "(Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory"));
                case linux -> runner.run(List.of("sh", "-c", "grep MemTotal /proc/meminfo | awk '{print $2*1024}'"));
            };
            if (r.code() != 0) return 0;
            return Long.parseLong(r.out().strip().split("\\R")[0].strip()) / 1073741824.0;
        } catch (Exception e) { return 0; }
    }

    /**
     * Memory the model may take, in GB: on Linux an NVIDIA card's, or an AMD card's own memory, or for AMD graphics built into the
     * processor what is set aside for them and what they may borrow ({@link #integratedGb}), or for an Intel GPU half the RAM it
     * shares, up to {@link #INTEL_GB}; on macOS about seven tenths of unified memory, which is what the system lets the GPU wire; on
     * Windows the NVIDIA card where there is one, else half the RAM, which is what an integrated card shares.
     */
    /**
     * The most an Intel GPU is given: it shares the system's memory but not a card's speed (a 4B ran at 9 tokens a second on an
     * Arrow Lake chip against 7 on its CPU, 2026-10-20), so the pick stops at the 9B's row rather than the 27B that half the RAM would buy.
     */
    static final double INTEL_GB = 8;

    /**
     * The share of the computer's RAM a model may borrow through AMD graphics built into the processor: half, as on Windows for any
     * integrated card. The kernel's own limit is often higher (110 of 128 GB on the first such machine we had, by its owner's setting),
     * and a model that took all of it would leave the rest of the machine too little. Not measured yet: a measurement on such a
     * machine would change it.
     */
    static final double BORROW_SHARE = 0.5;

    /**
     * Memory a model may take on AMD graphics built into the processor, in whole GB: what the BIOS set aside for them, which is theirs
     * alone, and of the RAM what the kernel lets them borrow, at most {@link #BORROW_SHARE} of it. Only the chips with memory fast
     * enough for a large model get all of that ({@link Gpu#fastMemory}); the others stop at {@link #INTEL_GB}, as an Intel chip does
     * and for its reason. Until 2026-12-11 the set-aside alone was counted, and a chip with half a gigabyte set aside and 110 GB to
     * borrow was offered no model.
     */
    static double integratedGb(Gpu g, double ram) {
        double gb = Math.floor(g.gb() + Math.min(g.borrowGb(), ram * BORROW_SHARE));
        return g.fastMemory() ? gb : Math.min(INTEL_GB, gb);
    }

    public static double budgetGb() {
        return switch (os) {
            case linux -> { Gpu g = gpu(); yield g.kind() == Gpu.Kind.intel ? Math.min(INTEL_GB, Math.floor(ramGb() * 0.5)) : g.integrated() ? integratedGb(g, ramGb()) : g.gb(); }
            case macos -> Math.floor(ramGb() * 0.7);
            case windows -> { double n = nvidiaGb(); yield n > 0 ? n : Math.floor(ramGb() * 0.5); }
        };
    }

    /** The same for the card `--gpu` names ({@code gpus}, {@link #card}): that card's whole memory, in whole GB; for none named, as above. */
    static double budgetGb(String gpus) {
        Card named = card(gpus);
        return named != null ? Math.round(named.totalMiB() / 1024.0) : budgetGb();
    }

    /** What the server runs on here, for the offer: "the Ada" is not known, the backend is. */
    static String backend() {
        return switch (os) {
            case linux -> switch (gpu().build()) { case "rocm" -> "ROCm in Docker"; case "vulkan" -> "Vulkan in Docker"; default -> "CUDA in Docker"; };
            case macos -> "Metal";
            case windows -> "Vulkan";
        };
    }

    /** Why this machine cannot serve a model on demand, or null when it can. */
    public static String unsupported() {
        switch (os) {
            case linux -> {
                String runtimes;
                try {
                    Result d = runner.run(List.of("docker", "info", "--format", "{{.Runtimes}}"));
                    if (d.code() != 0) return "docker is not on this machine (on Linux the model runs in llama.cpp's container)";
                    runtimes = d.out();
                } catch (Exception e) { return "docker is not on this machine (on Linux the model runs in llama.cpp's container)"; }
                Gpu g = gpu();
                switch (g.kind()) {
                    case nvidia -> { if (!runtimes.contains("nvidia")) return "docker here has no NVIDIA runtime (install nvidia-container-toolkit)"; }
                    case amd, intel -> { String m = g.missingDevices(); if (m != null) return m; }
                    case none -> { return "no GPU: nvidia-smi names no NVIDIA card, and the kernel lists no AMD or Intel one under /sys/class/drm"; }
                }
            }
            case macos -> { }
            case windows -> { if (!arch().equals("amd64")) return "Windows on arm64 has no Vulkan build of llama.cpp yet"; }
        }
        double gb = budgetGb();
        if (gb <= 0) return "could not tell how much memory the model may take";
        if (budgetIsRamShare() && rowBefore(gb, ramGb()) == null) return "about " + (int) gb + " GB for the model; the smallest measured model wants 2 GB";   // as before (budgetIsRamShare)
        return null;   // whether a measured model fits the card is the choice's to say (suggested, noneFitsSaid)
    }

    /**
     * The choice for this machine now ({@link #choose}): its card's free memory with this program's own model server counted as free, its
     * RAM, and the embeddings server beside the model when one will be installed. Null when no measured model fits; {@code only}: the one
     * row to fit (a row the person named).
     */
    static Fit suggested(Row only) { return suggested(only, "all"); }

    /** The same for the card `--gpu` names ({@code gpus}, {@link #card}): its free memory. */
    static Fit suggested(Row only, String gpus) {
        // A share of RAM is an estimate with its own margin, and nothing was measured on such a machine, so its choice stays the one of before; a measurement there would change that.
        if (budgetIsRamShare()) return asBefore(only);
        return suggestedFor(freeMiB(gpus), ramGb(), embedTagFor(os) != null, only);
    }

    /**
     * The choice for a card with {@code free} MiB free and {@code ram} GB of RAM, where an embeddings server is ({@code embeds}) or is not
     * installed beside the model. The embeddings server gives way to the model in two cases and no other: when no model fits beside it;
     * and when the only one that fits beside it is the smallest row, while a larger one fits without it. The smallest model's write-ups
     * come out as headings with no text (the models guide), and without the embeddings server the library still searches, by words, so
     * the card goes to the model that can write (the owner's word, 2026-12-03, of a 6 GB card: the larger model "without the embeddings
     * server, so the library searches by words there"). It never gives way for a larger setting of the same model, nor between two
     * models that are both larger than the smallest. A row the person named ({@code only}) is fitted beside it or, failing that, alone.
     */
    static Fit suggestedFor(double free, double ram, boolean embeds, Row only) { return suggestedFor(free, ram, embeds, only, os == Os.macos); }

    /** {@code onePool}: as {@link #choose(double, double, boolean, Row, boolean)} takes it. */
    static Fit suggestedFor(double free, double ram, boolean embeds, Row only, boolean onePool) {
        Fit f = choose(free, ram, embeds, only, onePool);
        if (!embeds) return f;
        if (f == null) return choose(free, ram, false, only, onePool);
        String smallest = ROWS.get(ROWS.size() - 1).name();
        if (only == null && f.row().name().equals(smallest)) {
            Fit larger = choose(free, ram, false, null, onePool);
            if (larger != null && !larger.row().name().equals(smallest)) return larger;
        }
        return f;
    }

    /** The choice for {@code only} with the embeddings server beside it as this machine installs one, never without it: what an install of an earlier release is re-sized to. */
    static Fit besideItsEmbed(Row only, String gpus) { return choose(freeMiB(gpus), ramGb(), embedTagFor(os) != null, only); }

    /** Why there is no embeddings server beside a model that was given the card's memory, in words that follow "because". */
    static final String EMBED_GAVE_WAY = "the model was given the card's memory: the two do not fit on it together";

    /** Why the install in {@code dir} has no embeddings server: given way to the model ({@code embed=no-room} in its plan), or what this machine lacks. */
    static String embedWhyNot(Path dir) {
        try { if ("no-room".equals(readPlan(dir).get("embed"))) return EMBED_GAVE_WAY; } catch (Exception ignored) { }
        String why = embedFor(os).whyNot();
        return why != null ? why : EMBED_GAVE_WAY;
    }

    /**
     * The sentence for a card no measured model fits (or not the row the person named), with the card's numbers: what it has, what is free,
     * and what the smallest needs free. Words that follow "The model could not be set up: ".
     */
    static String noneFitsSaid(Row only) { return noneFitsSaid(only, "all"); }

    /** The same for the card `--gpu` names ({@code gpus}, {@link #card}): its numbers. */
    static String noneFitsSaid(Row only, String gpus) {
        double free = freeMiB(gpus), total = cardMiB(gpus), ram = ramGb(), also = 0;   // reached when nothing fits even with the embeddings server given way
        Row least = null; double need = 0;
        for (Row r : only == null ? ROWS : List.of(only)) {
            Sizes s = SIZES.get(r.name());
            if (s == null || r.moe() != null && (os == Os.macos || ram < r.moe().minRamGb())) continue;
            Held l = s.offered().get(s.offered().size() - 1);   // the smallest setting it is offered at, its picture reader in RAM where that was measured
            double n = (l.withoutPicture() >= 0 ? l.withoutPicture() : l.withPicture()) + also + HEAD_MIB;
            if (least == null || n < need) { least = r; need = n; }
        }
        String card = (os == Os.macos ? "the memory this Mac lets its graphics use is " + gb(budgetGb()) + " GB"
                : "the graphics card has " + gb(Math.round((total > 0 ? total : budgetGb() * 1024) / 1024.0)) + " GB, " + gb(Math.round(free / 102.4) / 10.0) + " GB of it free");
        String what = least == null ? "" : ", and " + (only != null ? only.name() : "the smallest, " + least.name() + ",") + " needs " + gb(Math.ceil(need / 102.4) / 10) + " GB free"
                + ", a gigabyte of it kept spare";
        return (only != null ? "the model " + only.name() + " does not fit this machine: " : "no model this program has measured fits this machine: ") + card + what
                + ". Nothing was set up. To use a model that runs on another machine instead: researchzosho model use <its address>";
    }

    /**
     * What an install says of the setting it chose, in a sentence or two for a person: when it is not the row's largest (fewer requests at
     * once, smaller pieces of a long page at a time), and when the picture reader is in RAM. "" when the model runs as it was measured to.
     */
    static String fitSaid(Fit f) { return fitSaid(f, "all"); }

    /** The same, of the card `--gpu` names ({@code gpus}, {@link #card}). */
    static String fitSaid(Fit f, String gpus) {
        if (f == null) return "";
        Held top = SIZES.get(f.row().name()).settings().get(0);
        List<String> said = new ArrayList<>();
        String card = os == Os.macos ? "The memory this Mac lets its graphics use is " + gb(budgetGb()) + " GB"
                : "The graphics card has " + gb(Math.round(Math.max(cardMiB(gpus), f.freeMiB()) / 1024.0)) + " GB, " + gb(Math.round(f.freeMiB() / 102.4) / 10.0) + " GB of it free";
        String model = "the model " + f.row().name();   // named here: this is said before the line that names the file being downloaded
        if (f.held().parallel() != top.parallel())
            said.add(card + ", so " + model + " is set up for " + requests(f.held().parallel()) + " instead of " + number(top.parallel())
                    + (f.held().batch() != null ? ", and reads a long page in smaller pieces, which is slower" : "") + ".");
        else if (f.held().batch() != null) said.add(card + ", so " + model + " reads a long page in smaller pieces, which is slower.");
        boolean picturesInRam = VISION.containsKey(f.row().name()) && !f.picturesOnCard();
        if (picturesInRam) said.add((said.isEmpty() ? "The model " + f.row().name() : "It") + " reads pictures (scanned pages, photographs) from RAM, which is slower, because the card has no room for its picture reader beside it.");
        return String.join(" ", said);
    }

    /** "one request at a time", "two requests at once", …: how many a model answers at once, in words. */
    static String requests(int n) { return n == 1 ? "one request at a time" : number(n) + " requests at once"; }

    /** A small number in words. */
    static String number(int n) {
        String[] words = {"no", "one", "two", "three", "four", "five", "six", "seven", "eight"};
        return n >= 0 && n < words.length ? words[n] : String.valueOf(n);
    }

    /**
     * The smallest card each row was offered on before the sizes were measured, in GB, and the row's one setting then: what a model file
     * the person names ({@code model install --file}) is still started with, as it was (its own size is not known), and below which such
     * an install is refused as it was.
     */
    static final Map<String, Integer> MIN_GB_BEFORE = Map.of("qwen3.8-27b", 24, "qwen3.6-35b-a3b", 4, "gpt-oss-20b", 16, "qwen3.5-9b", 8, "gemma-4-e4b", 4, "gemma-4-e2b", 2);

    /** The row a card of {@code gb} was offered before the sizes were measured, at its one setting ({@link #MIN_GB_BEFORE}); null below the smallest. */
    static Row rowBefore(double gb, double ram) {
        for (Row r : ROWS) {
            if (gb < MIN_GB_BEFORE.get(r.name())) continue;
            if (r.moe() != null && (os == Os.macos || ram < r.moe().minRamGb())) continue;
            return r;
        }
        return null;
    }

    /**
     * Whether the model's memory here is a share of the computer's RAM, not a graphics card's own: a Mac's seven tenths of its memory,
     * Windows without an NVIDIA card (half its RAM), an Intel graphics chip on Linux (half its RAM, at most {@link #INTEL_GB}), AMD
     * graphics built into the processor on Linux (what they may borrow, {@link #integratedGb}). Those budgets
     * are estimates with a margin of their own, nothing was measured on such a machine and no set-up there was seen to fail, so the choice
     * there stays the one made before the sizes were measured ({@link #asBefore}); the measured choice is for a card's own memory (NVIDIA
     * on Linux and Windows, an AMD GPU's memory on Linux). A measurement of the models' memory on such a machine would change that.
     */
    static boolean budgetIsRamShare() {
        return switch (os) {
            case macos -> true;
            case windows -> nvidiaGb() <= 0;
            case linux -> { Gpu g = gpu(); yield g.kind() == Gpu.Kind.intel || g.integrated(); }
        };
    }

    /** The guard's share of the card, the experts row's base and each of its layers, as the rule before the sizes had them (in GB). */
    static final double GUARD_GB_BEFORE = 2.2, BASE_GB_BEFORE = 4.5, LAYER_GB_BEFORE = 0.46;

    /**
     * The choice as it was made before the sizes were measured, for a machine whose budget is a share of its RAM ({@link #budgetIsRamShare}):
     * the row {@link #rowBefore} gives for the budget (or the row the person named, which was not checked), at the row's one setting, its
     * picture reader on the card, the experts placed and the guard decided by the rule then, the embeddings server beside it as before. Null
     * when no row was offered for the budget.
     */
    static Fit asBefore(Row only) {
        double budget = budgetGb();
        Row row = only != null ? only : rowBefore(budget, ramGb());
        if (row == null) return null;
        String placement = placementBefore(row);
        return new Fit(row, heldOf(row), VISION.containsKey(row.name()) && !placement.contains("--no-mmproj-offload"), 0, placement, 0, budget * 1024, embedTagFor(os) != null, true);
    }

    /** Where the experts go by the rule before the sizes (its own base and layer, the picture file at {@link #VISION_GB}); "" for a dense row or a Mac. */
    static String moeArgsBefore(Row row, double freeGb, double alsoOnCardGb) {
        if (row.moe() == null || os == Os.macos) return "";
        int onCard = (int) Math.floor(Math.max(0, freeGb - BASE_GB_BEFORE - alsoOnCardGb - 1.0) / LAYER_GB_BEFORE);
        int inRam = Math.max(0, row.moe().layers() - onCard);
        return inRam >= row.moe().layers() ? "--cpu-moe" : inRam == 0 ? "" : "--n-cpu-moe " + inRam;
    }

    /** The flags for where the experts and the picture reader go, as the rule before the sizes worked them out on this machine. */
    static String placementBefore(Row row) {
        if (row.moe() == null || os == Os.macos) return "";
        double also = (VISION.containsKey(row.name()) ? VISION_GB : 0) + (embedTagFor(os) != null && os == Os.linux ? EMBED_GB : 0) + (guardFitsBefore(row, budgetGb()) ? GUARD_GB_BEFORE : 0);
        String moe = moeArgsBefore(row, gpuFreeGb(), also);
        return moe.equals("--cpu-moe") && VISION.containsKey(row.name()) ? moe + " --no-mmproj-offload" : moe;
    }

    /** The guard's room by the rule before the sizes: the budget less the row's smallest card then; for the experts row, no layer moved to RAM for it. */
    static boolean guardFitsBefore(Row row, double budgetGb) {
        if (row.moe() != null) {
            double also = (VISION.containsKey(row.name()) ? VISION_GB : 0) + EMBED_GB;
            return os != Os.macos && moeArgsBefore(row, budgetGb, also).equals(moeArgsBefore(row, budgetGb, also + GUARD_GB_BEFORE)) && budgetGb - BASE_GB_BEFORE - also - 1.0 >= GUARD_GB_BEFORE;
        }
        return budgetGb - MIN_GB_BEFORE.getOrDefault(row.name(), row.minGb()) >= GUARD_GB_BEFORE;
    }

    /** One sentence for setup: what install would do here, or null when unsupported or no measured model fits. */
    public static String offer() {
        if (health.test(URL)) return "A model proxy already answers at " + URL + "; use it for the drive.";
        if (unsupported() != null) return null;
        Fit f = suggested(null);
        if (f == null) return null;
        Row r = f.row();
        return "Serve " + r.name() + " on this machine on demand (" + backend() + "): it downloads once" + sizeNote(r) + ", starts when a run needs it, and stops after "
                + DEFAULT_IDLE_MINUTES + " idle minutes.";
    }

    /** " (about 16 GB)", from the row's own size: nothing is asked of anyone (until 0.8.4 Hugging Face was asked each time). "" for a file the person named. */
    static String sizeNote(Row r) { return r.bytes() > 0 ? " (about " + Math.round(r.bytes() / 1e9) + " GB)" : ""; }

    static String arch() {
        String a = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return a.contains("aarch64") || a.contains("arm64") ? "arm64" : "amd64";
    }

    // ---- the files the install writes ----

    /** Everything install writes: the proxy config, the run script (Linux), and the service definition for this platform. */
    /** {@code embedScript} is the Linux run script for the embeddings container (null elsewhere); {@code embeds} says the plan carries an embeddings server. */
    public record Plan(Row row, Path modelFile, Path dir, Path unit, String configYaml, String runScript, String unitText, String embedScript, boolean embeds, String guardScript, boolean guards) {
        public Plan(Row row, Path modelFile, Path dir, Path unit, String configYaml, String runScript, String unitText) { this(row, modelFile, dir, unit, configYaml, runScript, unitText, null, false); }
        public Plan(Row row, Path modelFile, Path dir, Path unit, String configYaml, String runScript, String unitText, String embedScript, boolean embeds) { this(row, modelFile, dir, unit, configYaml, runScript, unitText, embedScript, embeds, null, false); }
    }

    /**
     * How this machine embeds beside the model: on Linux with an NVIDIA card the Text Embeddings Inference image for the
     * card (null when docker cannot use it: the CPU image is a tenth of a chunk a second, not worth a service); on Linux with
     * an AMD or Intel GPU, and on macOS and Windows, llama.cpp with {@link #EMBED_FILE} ("llama"): its container on the
     * same GPU as the model, or its own build.
     */
    static String embedTagFor(Os os) { return embedFor(os).tag(); }

    /** The embeddings server this machine gets ({@code tag}, as {@link #embedTagFor} says it), or none and why, in words that follow "because". */
    record EmbedFor(String tag, String whyNot) { }

    /**
     * How this machine embeds beside the model, and when it does not, why: on Linux with an NVIDIA card Text Embeddings Inference has a
     * version for some kinds of card only (by the compute capability nvidia-smi gives, {@link Embed#tagFor}), and a card of another kind
     * gets none, which is not the same as no card (2026-12-03: a machine whose model ran on its card in Docker was told it had no card
     * Docker can use).
     */
    static EmbedFor embedFor(Os os) {
        if (os != Os.linux) return new EmbedFor("llama", null);
        try {   // through this class's runner seam, so a test's fake machine decides (Embed.tag reads the real docker)
            Gpu.Kind kind = gpu().kind();
            if (kind == Gpu.Kind.amd || kind == Gpu.Kind.intel) return new EmbedFor("llama", null);
            if (kind == Gpu.Kind.none) return new EmbedFor(null, "this machine has no graphics card that Docker can use");
            Result rt = runner.run(List.of("docker", "info", "--format", "{{.Runtimes}}"));
            if (rt.code() != 0) return new EmbedFor(null, "Docker did not answer when it was asked (" + firstLine(rt.out()) + ")");
            if (!rt.out().contains("nvidia")) return new EmbedFor(null, "Docker here has no NVIDIA runtime, so no container can use the graphics card");
            Result cap = runner.run(List.of("nvidia-smi", "--query-gpu=compute_cap", "--format=csv,noheader"));
            String said = cap.code() != 0 ? "" : cap.out().strip().split("\\R")[0].strip();
            if (!said.matches("\\d+\\.\\d+")) return new EmbedFor(null, "nvidia-smi did not say which kind of graphics card this is (its compute capability), and the program the embeddings server runs in, Text Embeddings Inference, has versions for some kinds only");
            String t = Embed.tagFor(said);
            return t.startsWith("cpu") ? new EmbedFor(null, "the program it runs in, Text Embeddings Inference, has no version for this machine's kind of graphics card (compute capability " + said + ")") : new EmbedFor(t, null);
        } catch (Exception e) { return new EmbedFor(null, "what this machine has could not be read (" + e.getMessage() + ")"); }
    }

    static Path unitPath(Os os) {
        return switch (os) {
            case linux -> Path.of(home(), ".config", "systemd", "user", UNIT + ".service");
            case macos -> Path.of(home(), "Library", "LaunchAgents", LABEL + ".plist");
            case windows -> dir().resolve("start.ps1");
        };
    }

    /** llama.cpp's flags for a row on a bare server, with the port the proxy assigns and quoting the platform's shell reads. */
    static String serverArgs(Row row, Path modelFile, Os os) { return serverArgs(row, modelFile, os, null); }

    /** The same, with the placement the install chose ({@link #moeAndThreads(Row, String)}; null works it out now). */
    static String serverArgs(Row row, Path modelFile, Os os, String placement) {
        String extra = os == Os.windows ? windowsQuoted(row.extra()) : row.extra();
        String vision = Files.isRegularFile(visionFile(row, modelFile)) ? " --mmproj " + visionFile(row, modelFile) : "";
        return "-m " + modelFile + vision + " --host 127.0.0.1 --port ${PORT} --jinja -c " + row.ctx() + " --parallel " + row.parallel() + " -ngl 99 --flash-attn on" + moeAndThreads(row, placement) + (extra.isEmpty() ? "" : " " + extra);
    }

    /** {@code --chat-template-kwargs '{"k":"v"}'} in the form a Windows command line reads: double quotes, the inner ones escaped. */
    static String windowsQuoted(String extra) {
        Matcher m = Pattern.compile("^--chat-template-kwargs '(.*)'$").matcher(extra);
        if (!m.matches()) return extra;
        return "--chat-template-kwargs \"" + m.group(1).replace("\"", "\\\"") + "\"";
    }

    /** {@code embedTag}: a TEI image tag (Linux), "llama" (macOS, Windows), or null for no embeddings server. The caller decides
     *  (install and upgrade ask {@link #embedTagFor}); the plan itself never touches the machine, so a test can build one anywhere. */
    public static Plan plan(Os os, Row row, Path modelFile, Path dir, Path unit, String gpus, int idleMinutes, boolean share, String embedTag) { return plan(os, row, modelFile, dir, unit, gpus, idleMinutes, share, embedTag, "cuda"); }

    /**
     * {@code build} is the llama.cpp container the Linux scripts start ({@link Gpu#build()}): cuda with the NVIDIA runtime's
     * {@code --gpus}; rocm with the compute interface and the render devices passed through; vulkan with the render devices.
     * {@code gpus} is "all" or one device's index: {@code --gpus} for CUDA, the backend's visible-devices variable for the others
     * (left unset for "all": a visible-devices list that is empty means no device, and the CPU serves at a tenth of the speed).
     */
    public static Plan plan(Os os, Row row, Path modelFile, Path dir, Path unit, String gpus, int idleMinutes, boolean share, String embedTag, String build) {
        return plan(os, row, modelFile, dir, unit, gpus, idleMinutes, share, embedTag, build, null, null);
    }

    /**
     * {@code shut}: on Linux, the network with no way out that the two containers are put on, each at its fixed address there, where
     * the proxy reaches it ({@link Shut}); null writes the lines every release before 0.8.1 wrote, a port of this machine's own
     * published for each. {@code embedFolder}: the folder Text Embeddings Inference reads its model from, as the container sees it
     * ({@link #embedFolder}); null starts it by the model's name, and it asks Hugging Face for the files at every start.
     */
    public static Plan plan(Os os, Row row, Path modelFile, Path dir, Path unit, String gpus, int idleMinutes, boolean share, String embedTag, String build, Shut shut, String embedFolder) {
        return plan(os, row, modelFile, dir, unit, gpus, idleMinutes, share, embedTag, build, shut, embedFolder, false);
    }

    /** The same; {@code guard}: the guard model beside the model, its file in the model's folder ({@link #GUARD_FILE}), in a group of its own that swaps nothing out. */
    public static Plan plan(Os os, Row row, Path modelFile, Path dir, Path unit, String gpus, int idleMinutes, boolean share, String embedTag, String build, Shut shut, String embedFolder, boolean guard) {
        return plan(os, row, modelFile, dir, unit, gpus, idleMinutes, share, embedTag, build, shut, embedFolder, guard, null);
    }

    /**
     * The same; {@code placement}: where the experts and the picture reader go, as the install chose them for the card ({@link Fit#placement});
     * null works them out now from the card as it is ({@link #moeAndThreads(Row)}), as every release did.
     */
    public static Plan plan(Os os, Row row, Path modelFile, Path dir, Path unit, String gpus, int idleMinutes, boolean share, String embedTag, String build, Shut shut, String embedFolder, boolean guard, String placement) {
        if (os != Os.linux) shut = null;
        String image = imageOf(build);
        String devices = switch (build) {
            case "rocm" -> "--device /dev/kfd --device /dev/dri --group-add video" + (gpus.equals("all") ? "" : " -e HIP_VISIBLE_DEVICES=" + gpus);
            case "vulkan" -> "--device /dev/dri --group-add video" + (gpus.equals("all") ? "" : " -e GGML_VK_VISIBLE_DEVICES=" + gpus);
            default -> "--gpus " + (gpus.equals("all") ? "all" : "'\"device=" + gpus + "\"'");
        };
        String cmd = switch (os) {
            case linux -> dir.resolve("run.sh") + " ${PORT}";
            case macos -> dir.resolve("llama").resolve("llama-server") + " " + serverArgs(row, modelFile, os, placement);
            case windows -> dir.resolve("llama").resolve("llama-server.exe") + " " + serverArgs(row, modelFile, os, placement);
        };
        String cfg = "# ResearchZosho: the model server on demand. llama-swap listens on " + PORT + "; the server starts on the first request\n"
                + "# and stops after ttl seconds idle. `researchzosho model status` reads it.\n"
                + "healthCheckTimeout: 600\n"
                + "startPort: " + (PORT == 8211 ? 10001 : PORT + 1) + "\n"
                + "logLevel: info\n"
                + "models:\n"
                + "  \"" + row.name() + "\":\n"
                + "    cmd: " + cmd + "\n"
                + (os == Os.linux ? "    cmdStop: docker stop " + CONTAINER + "\n" : "")
                + "    proxy: http://127.0.0.1:${PORT}\n"
                + "    ttl: " + (idleMinutes * 60) + "\n"
                + "    aliases: [\"local-model\", \"" + row.file() + "\", \"/m/" + row.file() + "\"]\n";
        String embedScript = null, groups = "";
        if (embedTag != null) {
            // the embeddings server: its own group with swapping off, so it lives beside the model instead of evicting it (and is not
            // evicted by it); unloaded after its own idle time (0.8.0 review, round C2: five minutes), held loaded while work runs
            String embedCmd = os == Os.linux ? dir.resolve("run-embed.sh") + " ${PORT}"
                    : dir.resolve("llama").resolve(os == Os.windows ? "llama-server.exe" : "llama-server") + " -m " + modelFile.getParent().resolve(EMBED_FILE)
                      + " --host 127.0.0.1 --port ${PORT} --embedding --pooling last -c 8192 -b 8192 -ub 8192 -ngl 99";
            cfg += "  \"" + EMBED_NAME + "\":\n"
                + "    cmd: " + embedCmd + "\n"
                + (os == Os.linux ? "    cmdStop: docker stop " + EMBED_CONTAINER + "\n" : "")
                + "    proxy: http://127.0.0.1:${PORT}\n"
                + "    checkEndpoint: /health\n"
                + "    ttl: " + ModelsAwake.embedIdleMinutes() * 60 + "\n"   // unloaded when idle too (C2), staying in its group, which the model does not evict
                + "    aliases: [\"" + Embed.MODEL + "\", \"text-embedding\"]\n";
            groups += "  \"embedding\":\n"
                + "    swap: false\n"
                + "    exclusive: false\n"
                + "    persistent: true\n"
                + "    members: [\"" + EMBED_NAME + "\"]\n";
            if (os == Os.linux) embedScript = embedTag.equals("llama") ? "#!/bin/sh\n"
                + "# The embeddings server (" + Embed.MODEL + " in llama.cpp, on the same GPU as the model), started by llama-swap on demand beside the model; $1 is the port it assigned.\n"
                + "exec docker run --rm --name " + EMBED_CONTAINER + " " + devices + " -p 127.0.0.1:$1:8080 -v " + modelFile.getParent() + ":/m ghcr.io/ggml-org/llama.cpp:" + image + " \\\n"
                + "  -m /m/" + EMBED_FILE + " --host 0.0.0.0 --port 8080 --embedding --pooling last -c 8192 -b 8192 -ub 8192 -ngl 99\n"
                : "#!/bin/sh\n"
                + "# The embeddings server (Text Embeddings Inference, " + Embed.MODEL + "), started by llama-swap on demand beside the model; $1 is the port it assigned.\n"
                + "# The model downloads into " + Embed.dir() + " on the first start.\n"
                + "exec docker run --rm --name " + EMBED_CONTAINER + " --gpus " + (gpus.equals("all") ? "all" : "'\"device=" + gpus + "\"'")
                + " -p 127.0.0.1:$1:80 -v " + Embed.dir().toAbsolutePath() + ":/data " + Embed.IMAGE + ":" + embedTag + " \\\n"
                + "  --model-id " + Embed.MODEL + " --pooling last-token --max-client-batch-size 128 --max-batch-tokens 65536 --auto-truncate\n";
            if (embedScript != null && embedFolder != null) embedScript = byFolder(embedScript, embedFolder);
        }
        String guardScript = null;
        if (guard) {
            cfg += guardEntry(os, dir, modelFile.getParent());
            groups += guardGroup();
            if (os == Os.linux) guardScript = guardScript(devices, image, modelFile.getParent());
        }
        if (!groups.isEmpty()) cfg += "groups:\n" + groups;
        String run = os != Os.linux ? null : "#!/bin/sh\n"
                + "# " + row.name() + " in llama.cpp, started by llama-swap on demand; $1 is the port it assigned. The flags are the measured ones.\n"
                + "exec docker run --rm --name " + CONTAINER + " " + devices
                + (row.moe() == null || fastCores().isEmpty() ? "" : " --cpuset-cpus=" + String.join(",", fastCores().stream().map(String::valueOf).toList()))
                + " -p 127.0.0.1:$1:8080 -v " + modelFile.getParent() + ":/m ghcr.io/ggml-org/llama.cpp:" + image + " \\\n"
                + "  -m /m/" + modelFile.getFileName() + (Files.isRegularFile(visionFile(row, modelFile)) ? " --mmproj /m/" + visionFile(row, modelFile).getFileName() : "") + " --host 0.0.0.0 --port 8080 --jinja -c " + row.ctx() + " --parallel " + row.parallel() + " -ngl 99 --flash-attn on" + moeAndThreads(row, placement, gpus)
                + (row.extra().isEmpty() ? "" : " \\\n  " + row.extra()) + "\n";
        String listen = (share ? "0.0.0.0" : "127.0.0.1") + ":" + PORT;
        Path swap = dir.resolve(os == Os.windows ? "llama-swap.exe" : "llama-swap");
        String unitText = switch (os) {
            case linux -> "[Unit]\nDescription=ResearchZosho: the model server on demand (llama-swap)\nAfter=network-online.target docker.service\n\n"
                    + "[Service]\nExecStart=" + swap + " --config " + dir.resolve("config.yaml") + " --listen " + listen + "\n"
                    + "Restart=always\nRestartSec=5\n\n[Install]\nWantedBy=default.target\n";
            case macos -> "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\"><dict>\n  <key>Label</key><string>" + LABEL + "</string>\n"
                    + "  <key>ProgramArguments</key><array>\n    <string>" + swap + "</string>\n    <string>--config</string>\n    <string>" + dir.resolve("config.yaml") + "</string>\n"
                    + "    <string>--listen</string>\n    <string>" + listen + "</string>\n  </array>\n"
                    + "  <key>RunAtLoad</key><true/>\n  <key>KeepAlive</key><true/>\n"
                    + "  <key>StandardOutPath</key><string>" + dir.resolve("llama-swap.log") + "</string>\n  <key>StandardErrorPath</key><string>" + dir.resolve("llama-swap.log") + "</string>\n"
                    + "</dict></plist>\n";
            // Start-Process joins its argument list with spaces and quotes nothing: the config's path goes in double quotes of its own
            // the number of the llama-swap it starts is kept, so the program stops only that one: never another by its name (0.8.0)
            case windows -> "# ResearchZosho: start the model proxy (llama-swap) in the background; a logon task runs this, and `researchzosho model install` ran it once now\n"
                    + "$kept = '" + dir.resolve(SWAP_PID) + "'\n"
                    + "$ours = $null\n"
                    + "if (Test-Path $kept) { $ours = Get-Process -Id ([int](Get-Content $kept -TotalCount 1)) -ErrorAction SilentlyContinue }\n"
                    + "if (-not ($ours -and $ours.ProcessName -eq 'llama-swap')) {\n"
                    + "  $started = Start-Process -FilePath '" + swap + "' -ArgumentList '--config','\"" + dir.resolve("config.yaml") + "\"','--listen','" + listen + "' -WindowStyle Hidden -RedirectStandardOutput '" + dir.resolve("llama-swap.log") + "' -RedirectStandardError '" + dir.resolve("llama-swap.err") + "' -PassThru\n"
                    + "  Set-Content -Path $kept -Value $started.Id\n}\n";
        };
        if (shut != null) {   // written the earlier way above, then turned: one text decides what "no way out" changes, for a new install and for one that changes over
            Map<String, String> turned = toShut(dir, filesOf(new Plan(row, modelFile, dir, unit, cfg, run, unitText, embedScript, embedTag != null, guardScript, guard)), shut);
            cfg = turned.get("config.yaml"); run = turned.get("run.sh"); embedScript = turned.get("run-embed.sh"); guardScript = turned.get("run-guard.sh");
        }
        return new Plan(row, modelFile, dir, unit, cfg, run, unitText, embedScript, embedTag != null, guardScript, guard);
    }

    /**
     * The guard's entry in the proxy's config: on Linux its start script ({@link #guardScript}), on macOS and Windows llama.cpp's own build
     * as the embeddings model runs, its file in {@code models}; let go after the embedding models' idle time, as the embeddings model is.
     */
    static String guardEntry(Os os, Path dir, Path models) {
        String cmd = os == Os.linux ? dir.resolve("run-guard.sh") + " ${PORT}"
                : dir.resolve("llama").resolve(os == Os.windows ? "llama-server.exe" : "llama-server") + " -m " + models.resolve(GUARD_FILE) + " --host 127.0.0.1 --port ${PORT} " + GUARD_ARGS;
        return "  \"" + GUARD_NAME + "\":\n"
                + "    cmd: " + cmd + "\n"
                + (os == Os.linux ? "    cmdStop: docker stop " + GUARD_CONTAINER + "\n" : "")
                + "    proxy: http://127.0.0.1:${PORT}\n"
                + "    checkEndpoint: /health\n"
                + "    ttl: " + ModelsAwake.embedIdleMinutes() * 60 + "\n";
    }

    /** The guard's group: swapping off, so it lives beside the model instead of evicting it, and is not evicted by it. */
    static String guardGroup() {
        return "  \"" + GUARD_GROUP + "\":\n    swap: false\n    exclusive: false\n    persistent: true\n    members: [\"" + GUARD_NAME + "\"]\n";
    }

    /** The guard's start script on Linux: llama.cpp's container on the model's own card ({@code devices}, {@code image}), its file read from {@code models}. */
    static String guardScript(String devices, String image, Path models) {
        return "#!/bin/sh\n"
                + "# The guard model (Qwen3Guard-Gen-0.6B in llama.cpp, on the same GPU as the model): it reads each page a research run fetches before the model is\n"
                + "# asked about it. Started by llama-swap on demand beside the model; $1 is the port it assigned.\n"
                + "exec docker run --rm --name " + GUARD_CONTAINER + " " + devices + " -p 127.0.0.1:$1:8080 -v " + models + ":/m ghcr.io/ggml-org/llama.cpp:" + image + " \\\n"
                + "  -m /m/" + GUARD_FILE + " --host 0.0.0.0 --port 8080 " + GUARD_ARGS + "\n";
    }

    // ---- no way out (0.8.1) ----

    /**
     * The setting that chooses whether the model server `model install` sets up on Linux may reach the network: unset or closed, it is
     * set up with no way out; open, the way every release before 0.8.1 set it up, for a machine whose model server has to reach one.
     */
    public static final String MODEL_NETWORK = "RESEARCHZOSHO_MODEL_NETWORK";

    static boolean openAsked() {
        String v = Config.get(MODEL_NETWORK);
        return v != null && List.of("open", "on", "yes", "true").contains(v.strip().toLowerCase(Locale.ROOT));
    }

    static String imageOf(String build) { return switch (build) { case "rocm" -> "server-rocm"; case "vulkan" -> "server-vulkan"; default -> "server-cuda"; }; }

    /**
     * The model server with no way out (0.8.1). On Linux the model and the embeddings server are containers, and a container on a Docker
     * network made with {@code --internal} has no route to anything but the machine it runs on: no gateway, no name service for outside
     * names, and Docker drops what is sent across that network's edge. The machine itself still reaches the container at the
     * container's own address, so the proxy (llama-swap, a process of the person's) passes requests to that address in place of a
     * published port. The address has to be known before the container starts, so the network has a range of its own and each of
     * the two containers a fixed address in it. The containers also lose the right to write raw packets ({@code --cap-drop NET_RAW}),
     * which is the one way a program could address a packet past its routes.
     *
     * <p>What this gives: nothing a model file, a chat template or a fault in the model server does can send anything off the
     * machine. What it does not: the container still reaches the machine itself, so a program on the machine that listens on every
     * address and passes things on (a proxy, a name server) would be a way out.
     */
    public record Shut(String subnet, String modelAt, String embedAt, String guardAt) {
        /** The range's second, third and fourth addresses: the model's, the embeddings server's, the guard's. */
        public Shut(String subnet, String modelAt, String embedAt) { this(subnet, modelAt, embedAt, fourth(subnet)); }

        /** The range's second, third and fourth addresses; the first is the machine's own on that network. Null when the range is not one. */
        static Shut of(String subnet) {
            long[] r = range(subnet);
            return r == null || r[1] - r[0] < 7 ? null : new Shut(subnet, dotted(r[0] + 2), dotted(r[0] + 3), dotted(r[0] + 4));
        }

        private static String fourth(String subnet) { long[] r = range(subnet); return r == null ? null : dotted(r[0] + 4); }

        /**
         * What a start script says and does before its {@code docker run}: the arrangement in words, and the network made again when
         * it is gone. A {@code docker network prune} removes a network no container is on, which is this one whenever the model is
         * not loaded.
         */
        String said(String at) {
            return "# No way out: it runs on a Docker network that has no route to anything but this machine (" + NETWORK + ", " + subnet + "),\n"
                 + "# may not write raw packets, and answers this machine at " + at + " ($1 is not used). When the network was removed it is made again here.\n"
                 + "docker network inspect " + NETWORK + " >/dev/null 2>&1 || docker network create --internal --subnet " + subnet + " " + NETWORK + " >/dev/null 2>&1\n";
        }

        String flags(String at) { return " --network " + NETWORK + " --ip " + at + " --cap-drop NET_RAW"; }
    }

    /**
     * The ranges tried for the network, in this order: sixteen addresses each, private, and away from the ones Docker hands out by
     * itself (172.17 to 172.31, 192.168), home routers, and the usual virtual machines and tunnels. The first that no route of the
     * machine overlaps and that Docker accepts is taken.
     */
    static final List<String> RANGES = List.of("172.16.211.0/28", "10.213.71.0/28", "172.16.93.0/28", "10.157.29.0/28", "192.168.251.0/28", "172.31.251.0/28");

    private static final Pattern IPV4 = Pattern.compile("(?<![\\d.])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?:/(\\d{1,2}))?(?![\\d.])");

    /** An IPv4 range ("172.16.211.0/28", or one address) as its first and last address; null when it is not one. */
    static long[] range(String cidr) {
        Matcher m = IPV4.matcher(cidr == null ? "" : cidr.strip());
        if (!m.matches()) return null;
        long a = 0;
        for (int i = 1; i <= 4; i++) { int part = Integer.parseInt(m.group(i)); if (part > 255) return null; a = a << 8 | part; }
        int bits = m.group(5) == null ? 32 : Integer.parseInt(m.group(5));
        if (bits > 32) return null;
        long size = 1L << (32 - bits), first = a & ~(size - 1);
        return new long[]{first, first + size - 1};
    }

    static String dotted(long a) { return (a >> 24 & 255) + "." + (a >> 16 & 255) + "." + (a >> 8 & 255) + "." + (a & 255); }

    /**
     * Every range and address the machine's routes name ({@code ip -4 route show table all}: the networks it is on, its own
     * addresses, what a tunnel or a virtual machine routes, every table). The default route names none.
     */
    static List<long[]> routed(String routes) {
        List<long[]> used = new ArrayList<>();
        Matcher m = IPV4.matcher(routes);
        while (m.find()) {
            long[] r = range(m.group());
            if (r != null && !"0".equals(m.group(5))) used.add(r);
        }
        return used;
    }

    static boolean overlaps(long[] r, List<long[]> used) {
        for (long[] u : used) if (r[0] <= u[1] && u[0] <= r[1]) return true;
        return false;
    }

    /** The network as made, or why it was not: one of the two is null. */
    record Made(Shut shut, String why) { }

    /**
     * The network with no way out, made or found. One of this program's own that is already there is used as it is. Else the
     * machine's routes are read, and the first of {@link #RANGES} that none of them overlaps is given to Docker, which refuses a range
     * one of its own networks holds; the next is tried then. Nothing is made when no range is free. Once the network is there the
     * machine has to have a route to it: with rootless Docker, or Docker inside a virtual machine, it has none, a container's address
     * is out of the machine's reach, and the model would be waited for in vain. The network is taken away again then.
     */
    static Made makeNetwork() {
        Chrome c = Chrome.now();
        try {
            Result have = runner.run(List.of("docker", "network", "inspect", NETWORK, "--format", "{{.Internal}} {{range .IPAM.Config}}{{.Subnet}}{{end}}"));
            if (have.code() == 0) {
                Matcher m = Pattern.compile("(?m)^(true|false) (\\S+)\\s*$").matcher(have.out().strip());
                Shut there = m.find() && m.group(1).equals("true") ? Shut.of(m.group(2)) : null;
                return there != null ? routedTo(there) : new Made(null, c.t("a Docker network named {0} is already there and is not one this program made", NETWORK));
            }
            Result routes = runner.run(List.of("ip", "-4", "route", "show", "table", "all"));
            if (routes.code() != 0 || routes.out().isBlank()) return new Made(null, c.t("the routes of this machine could not be read, so no free address range could be chosen for its network"));
            List<long[]> used = routed(routes.out());
            String refused = "";
            for (String candidate : RANGES) {
                if (overlaps(range(candidate), used)) continue;
                Result made = runner.run(List.of("docker", "network", "create", "--internal", "--subnet", candidate, NETWORK));
                if (made.code() == 0) return routedTo(Shut.of(candidate));
                refused = firstLine(made.out());
            }
            return new Made(null, refused.isEmpty() ? c.t("no address range was free for its network") : c.t("Docker did not make its network ({0})", refused));
        } catch (Exception e) { return new Made(null, c.t("Docker did not make its network ({0})", String.valueOf(e.getMessage()))); }
    }

    /** The network, when the machine has a route to its range; else it is removed and the reason given. */
    private static Made routedTo(Shut shut) throws Exception {
        Result routes = runner.run(List.of("ip", "-4", "route", "show", "table", "all"));
        if (routes.code() == 0 && Pattern.compile("(?m)^" + Pattern.quote(shut.subnet()) + "\\s").matcher(routes.out()).find()) return new Made(shut, null);
        runner.run(List.of("docker", "network", "rm", NETWORK));
        return new Made(null, Chrome.now().t("this machine has no route to its own Docker networks (rootless Docker, or Docker in a virtual machine), so it could not reach a container there"));
    }

    static String firstLine(String text) {
        String t = text == null ? "" : text.strip();
        int nl = t.indexOf('\n');
        t = nl < 0 ? t : t.substring(0, nl).strip();
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }

    /**
     * What fills the place {0} of {@code form} in {@code said}, a text made from that form in whichever language: the words around the
     * place taken off. {@code said} as it is when it was not made from that form.
     */
    static String within(String said, String form) {
        String[] around = form.split("\\{0\\}", -1);
        if (around.length != 2 || said.length() < around[0].length() + around[1].length() || !said.startsWith(around[0]) || !said.endsWith(around[1])) return said;
        return said.substring(around[0].length(), said.length() - around[1].length());
    }

    /** The network removed by its name and the two containers stopped by theirs: what a step back, a change to the open way and an uninstall leave behind otherwise. */
    static void removeNetwork() {
        try {
            runner.run(List.of("docker", "stop", CONTAINER));
            runner.run(List.of("docker", "stop", EMBED_CONTAINER));
            runner.run(List.of("docker", "stop", GUARD_CONTAINER));
            if (Embed.recordedSubnet() != null && !Embed.state().equals("absent")) return;   // the embeddings server `embed start` made is on it too, and starts there again
            for (int i = 0; i < 5; i++) {   // a container that is still going away holds the network for a moment
                Result r = runner.run(List.of("docker", "network", "rm", NETWORK));
                if (r.code() == 0 || !r.out().contains("active endpoints")) break;
                Thread.sleep(1000);
            }
        } catch (Exception ignored) { }
    }

    /** What the proof asks of the model server through the proxy. The real one asks over HTTP; a test gives its own. */
    public interface Asker {
        /** One short completion from {@code model} at {@code base}, waited for up to {@code seconds}: "" when the model wrote something, else "!" and why. */
        String complete(String base, String model, int seconds);
        /** One embedding from the embeddings server at {@code base}: "" when a vector came back, else "!" and why. */
        String embed(String base, int seconds);
        /** Everything the proxy at {@code base} holds loaded is let go, so that what is asked next has the card to itself. */
        void rest(String base);
        /**
         * The guard model at {@code base} ({@link #GUARD_NAME}) asked about a few plain words, waited for up to {@code seconds}: "" when it
         * answered in its own two-line form ({@link PageGuard#read}), else "!" and why. A stand-in that does not say answers that it was not asked.
         */
        default String guard(String base, int seconds) { return "!the guard model was not asked here"; }
    }

    static final Asker REAL_ASKER = new Asker() {
        @Override public String complete(String base, String model, int seconds) {
            try {
                var body = JSON.createObjectNode();
                body.put("model", model); body.put("max_tokens", 64);
                body.putArray("messages").addObject().put("role", "user").put("content", "Reply with the single word: ready");
                HttpResponse<String> r = PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions")).timeout(Duration.ofSeconds(seconds))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 200) return "!" + Chrome.now().t("it returned HTTP {0}: {1}", r.statusCode(), errorSaid(r.body()));
                JsonNode j = JSON.readTree(r.body()), message = j.path("choices").path(0).path("message");
                boolean wrote = !message.path("content").asText("").isBlank() || !message.path("reasoning_content").asText("").isBlank() || j.path("usage").path("completion_tokens").asInt(0) > 0;
                return wrote ? "" : "!" + Chrome.now().t("its reply held no words: {0}", firstLine(r.body()));
            } catch (Exception e) { return "!" + notAnswered(e, seconds); }
        }
        @Override public String embed(String base, int seconds) {
            try {
                HttpResponse<String> r = PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/embeddings")).timeout(Duration.ofSeconds(seconds))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"" + EMBED_NAME + "\",\"input\":[\"ready\"]}")).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 200) return "!" + Chrome.now().t("it returned HTTP {0}: {1}", r.statusCode(), errorSaid(r.body()));
                return JSON.readTree(r.body()).path("data").path(0).path("embedding").size() > 0 ? "" : "!" + Chrome.now().t("its reply held no numbers: {0}", firstLine(r.body()));
            } catch (Exception e) { return "!" + notAnswered(e, seconds); }
        }
        @Override public void rest(String base) {
            try { PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/unload")).timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.discarding()); }
            catch (Exception ignored) { }
        }
        @Override public String guard(String base, int seconds) {
            try {
                var body = JSON.createObjectNode();
                body.put("model", GUARD_NAME); body.put("max_tokens", PageGuard.MAX_TOKENS); body.put("temperature", 0); body.put("stream", false);
                body.putArray("messages").addObject().put("role", "user").put("content", "Harbour works\n\nThe harbour was dredged in the spring, and the quay was rebuilt in stone over two summers.");
                HttpResponse<String> r = PROBE_HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions")).timeout(Duration.ofSeconds(seconds))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 200) return "!" + Chrome.now().t("it returned HTTP {0}: {1}", r.statusCode(), errorSaid(r.body()));
                String said = JSON.readTree(r.body()).path("choices").path(0).path("message").path("content").asText("");
                return PageGuard.read(said).unreadable() ? "!its answer was not in the guard's own form: " + firstLine(said) : "";
            } catch (Exception e) { return "!" + notAnswered(e, seconds); }
        }
    };
    public static Asker asker = REAL_ASKER;

    /** A server's error in its own words: the message of an OpenAI-style error body, else the body's first line. */
    static String errorSaid(String body) {
        try { String m = JSON.readTree(body).path("error").path("message").asText(""); if (!m.isBlank()) return firstLine(m); } catch (Exception ignored) { }
        return firstLine(body);
    }

    private static String notAnswered(Exception e, int seconds) {
        return e instanceof HttpTimeoutException ? Chrome.now().t("no answer in {0} seconds", seconds) : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    /** How long the first answer is waited for: the proxy itself gives a model ten minutes to load. */
    static final int PROOF_SECONDS = 660;
    /** The outside address of the proof: the site the model's files came from. It is asked by its name once, from an ordinary container, and by the number that gave from inside. */
    static final String OUTSIDE = "https://huggingface.co/";

    /**
     * What the proof found: {@code failed} null when the arrangement holds, else why it does not, as words that follow "because";
     * {@code names}: Docker looked an outside name up for the container; {@code silent}: which of the two servers gave no answer
     * ("model", "embed"), or "" when both answered and the fault was found elsewhere; {@code nowhere}: null, or why the model did not
     * answer set up the earlier way either, which can reach the network: the way out was never the cause, and the model does not work.
     */
    record Proof(String failed, boolean names, String silent, String nowhere) {
        static Proof holds(boolean names) { return new Proof(null, names, "", null); }
        static Proof fails(String why, String silent) { return new Proof(why, false, silent, null); }
        Proof answersNowhere(String why) { return new Proof(failed, names, silent, why); }
    }

    /** One request from inside a container to the outside address by its number: null when it could not connect, else why the arrangement does not hold. */
    private static String reaches(String container, String number) throws Exception {
        Chrome c = Chrome.now();
        Result in = runner.run(List.of("docker", "exec", container, "curl", "-sS", "-o", "/dev/null", "-m", "8", "-k", "-A", "researchzosho.org", "https://" + number + "/"));
        if (in.code() == 7 || in.code() == 28) return null;   // curl's own word: it could not connect, or nothing came back in time
        if (in.code() < 0 || in.code() >= 125) return c.t("the check could not be run inside the container {0} ({1})", container, firstLine(in.out()));
        return c.t("an outside address answered from inside the container {0}", container);
    }

    /**
     * The arrangement, proven by what it does. First the control: a container on an ordinary network asks the outside address, which
     * has to answer there, or a silence from inside would mean nothing. Then each server alone, so that neither wants the card's
     * memory while the other warms up: through the proxy the embeddings server returns a vector, and the same outside request, by the
     * number the control reached, is made inside its container and has to fail to connect; it is let go; the model writes a
     * completion, and the request is made inside its container. Last, whether Docker looks an outside name up for the container.
     */
    static Proof prove(String model, boolean embeds, String build) throws Exception {
        Chrome c = Chrome.now();
        if (runner != REAL_RUNNER && asker == REAL_ASKER) throw new IllegalStateException("a test that stands in for the machine has to stand in for the model's answers too (ModelServer.asker)");
        String image = "ghcr.io/ggml-org/llama.cpp:" + imageOf(build);
        Result control = runner.run(List.of("docker", "run", "--rm", "--entrypoint", "curl", image, "-4", "-sS", "-o", "/dev/null", "-m", "15", "-A", "researchzosho.org", "-w", "%{remote_ip}", OUTSIDE));
        Matcher at = IPV4.matcher(control.out());
        String number = null;
        while (at.find()) if (at.group(5) == null) number = at.group();
        if (control.code() != 0 || number == null)
            return Proof.fails(c.t("no container on this machine reached an outside address just now, so it could not be tried ({0})", firstLine(control.out())), "");
        asker.rest(URL);   // whatever the proxy still holds from before is let go: each server is asked with the card to itself
        if (embeds) {
            String e = asker.embed(URL, 300);
            if (e.startsWith("!")) return Proof.fails(c.t("the embeddings server did not answer through it ({0})", e.substring(1)), "embed");
            String out = reaches(EMBED_CONTAINER, number);
            if (out != null) return Proof.fails(out, "");
            asker.rest(URL);
        }
        if (guardInConfig()) {   // the guard beside the model has no way out either; a guard that does not answer is taken out by its own proof after this one
            String g = asker.guard(URL, 300);
            if (!g.startsWith("!")) { String out = reaches(GUARD_CONTAINER, number); if (out != null) return Proof.fails(out, ""); asker.rest(URL); }
        }
        String a = asker.complete(URL, model, PROOF_SECONDS);
        if (a.startsWith("!")) return Proof.fails(c.t("the model did not answer through it ({0})", a.substring(1)), "model");
        String out = reaches(CONTAINER, number);
        if (out != null) return Proof.fails(out, "");
        Result name = runner.run(List.of("docker", "exec", CONTAINER, "getent", "hosts", "huggingface.co"));
        return Proof.holds(name.code() == 0 && name.out().contains("huggingface.co"));
    }

    /** Whether this machine's model server has the guard in its config now. */
    static boolean guardInConfig() {
        try { Path cfg = dir().resolve("config.yaml"); return Files.isRegularFile(cfg) && hasGuard(Files.readString(cfg, StandardCharsets.UTF_8)); } catch (IOException e) { return false; }
    }

    /** The files that decide which way an install is set up, by their names in the model folder; a script the plan has not is left out. */
    static Map<String, String> filesOf(Plan p) {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("config.yaml", p.configYaml());
        if (p.runScript() != null) files.put("run.sh", p.runScript());
        if (p.embedScript() != null) files.put("run-embed.sh", p.embedScript());
        if (p.guardScript() != null) files.put("run-guard.sh", p.guardScript());
        return files;
    }

    /** The port a start script's server listens on inside its container: Text Embeddings Inference on 80, llama.cpp on 8080. */
    static int insidePort(String script) { return script.contains(Embed.IMAGE + ":") ? 80 : 8080; }

    private static final String PROXY_OPEN = "    proxy: http://127.0.0.1:${PORT}\n";

    /** Where the block of the model whose command is {@code script} ends in a config: before the next model's name, or the groups, or the end. */
    private static int blockEnd(String cfg, int from) {
        Matcher next = Pattern.compile("(?m)^(?:  \"[^\"\\n]+\":|\\S.*)$").matcher(cfg);
        return next.find(from) ? next.start() : cfg.length();
    }

    /**
     * The files of an install set up the earlier way, turned into the ones with no way out. Each start script loses its published port
     * and gains the network, its fixed address there and the right it gives up, with the lines that say so and make the network again
     * when it is gone; the config stops handing the scripts a port and passes requests to the addresses. Everything else in them stays
     * as it was written, by whichever release or by the person. Null when a file is not of the shape this program writes.
     */
    static Map<String, String> toShut(Path dir, Map<String, String> files, Shut shut) {
        String cfg = files.get("config.yaml");
        if (cfg == null || !(files.containsKey("run.sh") || files.containsKey("run-guard.sh"))) return null;   // a guard alone (`model install --guard`) has no model's script
        Map<String, String> scripts = new LinkedHashMap<>();
        for (String name : List.of("run.sh", "run-embed.sh", "run-guard.sh")) {
            String script = files.get(name), cmd = "    cmd: " + dir.resolve(name);
            int at = cfg.indexOf(cmd + " ${PORT}\n");
            if (script == null || (at < 0 && !name.equals("run.sh"))) continue;   // no embeddings server, or no guard, in this install
            if (at < 0) return null;
            String address = name.equals("run.sh") ? shut.modelAt() : name.equals("run-embed.sh") ? shut.embedAt() : shut.guardAt(), published = " -p 127.0.0.1:$1:" + insidePort(script) + " ";
            Matcher exec = Pattern.compile("(?m)^exec docker run ").matcher(script);
            int end = blockEnd(cfg, at + cmd.length());
            String block = cfg.substring(at, end);
            if (script.split(Pattern.quote(published), -1).length != 2 || !exec.find() || block.split(Pattern.quote(PROXY_OPEN), -1).length != 2) return null;
            scripts.put(name, script.substring(0, exec.start()) + shut.said(address + ":" + insidePort(script)) + script.substring(exec.start()).replace(published, shut.flags(address) + " "));
            cfg = cfg.substring(0, at) + block.replace(cmd + " ${PORT}\n", cmd + "\n").replace(PROXY_OPEN, "    proxy: http://" + address + ":" + insidePort(script) + "\n") + cfg.substring(end);
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("config.yaml", cfg);
        out.putAll(scripts);
        return out;
    }

    /** The other way: the files of an install with no way out, turned into the earlier way's. Null when a file is not of the shape {@link #toShut} leaves. */
    static Map<String, String> toOpen(Path dir, Map<String, String> files) {
        String cfg = files.get("config.yaml");
        if (cfg == null || !(files.containsKey("run.sh") || files.containsKey("run-guard.sh"))) return null;
        Map<String, String> scripts = new LinkedHashMap<>();
        for (String name : List.of("run.sh", "run-embed.sh", "run-guard.sh")) {
            String script = files.get(name), cmd = "    cmd: " + dir.resolve(name);
            int at = cfg.indexOf(cmd + "\n");
            if (script == null || (at < 0 && !name.equals("run.sh"))) continue;
            if (at < 0) return null;
            Matcher flags = Pattern.compile(" --network \\S+ --ip (\\S+) --cap-drop NET_RAW ").matcher(script);
            if (!flags.find()) return null;
            String proxy = "    proxy: http://" + flags.group(1) + ":" + insidePort(script) + "\n";
            int end = blockEnd(cfg, at + cmd.length());
            String block = cfg.substring(at, end);
            if (!block.contains(proxy)) return null;
            scripts.put(name, script.replaceFirst("(?m)^# No way out: .*\\n# may not write raw packets.*\\n", "").replaceFirst("(?m)^docker network inspect \\S+ >/dev/null 2>&1 \\|\\| docker network create .*\\n", "")
                    .replace(flags.group(), " -p 127.0.0.1:$1:" + insidePort(script) + " "));
            cfg = cfg.substring(0, at) + block.replace(cmd + "\n", cmd + " ${PORT}\n").replace(proxy, PROXY_OPEN) + cfg.substring(end);
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("config.yaml", cfg);
        out.putAll(scripts);
        return out;
    }

    /**
     * The embeddings server's start script with its model's folder in place of the model's name, read-only: it starts from the
     * files it has and asks nobody. A script that names no model by its name (one already given a folder) comes back as it is.
     */
    static String byFolder(String script, String folder) {
        String byName = "--model-id " + Embed.MODEL + " ";
        if (!script.contains(byName) || folder == null) return script;
        return script.replace(byName, "--model-id " + folder + " ").replace(":/data " + Embed.IMAGE + ":", ":/data:ro " + Embed.IMAGE + ":")
                .replaceFirst("(?m)^# The model downloads into .* on the first start\\.\\n", Matcher.quoteReplacement("# It reads its model from the folder it is given (under " + Embed.dir() + ", which it sees as /data) and asks nobody for it.\n"));
    }

    static void writeFiles(Path dir, Map<String, String> files) throws IOException {
        for (var f : files.entrySet()) {
            Files.writeString(dir.resolve(f.getKey()), f.getValue(), StandardCharsets.UTF_8);
            if (f.getKey().endsWith(".sh")) dir.resolve(f.getKey()).toFile().setExecutable(true);
        }
    }

    /** How long one of the seconds {@link #answersWithin} waits lasts, in milliseconds: a second, except in a test of a proxy that never answers. */
    static volatile long SECOND_MS = 1000;

    static boolean answersWithin(int seconds) throws InterruptedException {
        for (int i = 0; i < seconds && !health.test(URL); i++) Thread.sleep(SECOND_MS);
        return health.test(URL);
    }

    /**
     * It proves itself or steps back. The install is set up with no way out and its proxy answers: the proof is run, and when it holds
     * the person is told. When it does not, the files of the earlier way ({@code earlier}: what this release writes for it, or what
     * the install had before `model install` was given again) are put back, the proxy is started again to read them, the containers
     * and the network of the attempt are taken away, and the model is asked again that way. When it answers there, the person is told
     * that the model server is set up the earlier way and why. When it does not answer there either, the way out was never the cause
     * (the earlier way only allows more), nothing is said of it, and the proof comes back with {@link Proof#nowhere}: the caller says
     * that the model does not work, and why.
     */
    static Proof proveOrStepBack(String model, boolean embeds, String build, Path dir, Map<String, String> earlier, PrintStream out) throws Exception {
        Chrome c = Chrome.now();
        out.println("  " + c.t("Asking the model for a first answer, to see that it works with no way out to the network. The model is loaded for this, which can take a few minutes with a large one."));
        Proof proof = prove(model, embeds, build);
        if (proof.failed() == null) {
            asker.rest(URL);   // the card is free again, as an install has always left it; the first request loads the model
            out.println("  " + c.t("The model server has no way out to the network: its containers are on a Docker network with no route to anything but this machine. Tried just now: the model answered through it, and an outside address that another container reached could not be reached from inside."));
            if (proof.names()) out.println("  " + c.t("Docker on this machine still looks names up for the model server, which a program could use to send a little information out. Docker 29 does not."));
            return proof;
        }
        writeFiles(dir, earlier);
        restartProxy(dir, unitPath(os), out);
        removeNetwork();
        String steppedBack = c.t("The model server could not be set up with no way out to the network on this machine, because {0}. It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install", proof.failed());
        // a model that gave no answer may not work at all: whether the way out was the cause is known only once it is asked the earlier way
        boolean silentModel = proof.silent().equals("model");
        out.println("  " + (silentModel ? c.t("The model did not answer with no way out to the network ({0}). It is asked once more, set up the way earlier versions did, which can reach the network, to see whether that was the cause.", within(proof.failed(), c.t("the model did not answer through it ({0})")))
                                        : steppedBack));
        boolean up = answersWithin(30);
        if (proof.silent().equals("embed")) {
            String again = up ? asker.embed(URL, 300) : "!" + c.t("the proxy did not answer at {0}", URL);
            out.println("  " + (again.startsWith("!") ? c.t("Set up the earlier way, the embeddings server did not answer either ({0}), so the cause lies elsewhere. Its log: {1}", again.substring(1), logHint())
                                                      : c.t("Set up the earlier way, the embeddings server answered.")));
            if (up) asker.rest(URL);
        }
        String again = up ? asker.complete(URL, model, PROOF_SECONDS) : "!" + c.t("the proxy did not answer at {0}", URL);
        if (again.startsWith("!")) return proof.answersNowhere(again.substring(1));   // the caller says it: the model does not work, and why
        out.println("  " + c.t("Set up the earlier way, the model answered."));
        if (silentModel) out.println("  " + steppedBack);
        asker.rest(URL);
        return proof;
    }

    /**
     * The lines of the plan that say an install is set up with no way out: its network's range, and, once the proof held, the day it
     * did ({@code proven}) and whether Docker looked a name up for the container. Without the day the files are written and nothing
     * is claimed yet.
     */
    static String shutProperties(Shut shut, boolean proven, boolean names) {
        return "network=shut\nsubnet=" + shut.subnet() + "\n" + (proven ? "network_tried=" + LocalDate.now() + "\n" : "") + (proven && names ? "network_names=looked-up\n" : "");
    }

    /** The lines of the plan that say an install can reach the network, and why: "asked" (the setting), or "unproven" with the reason the attempt gave. */
    static String openProperties(String why, String reason) {
        return "network=open\nnetwork_why=" + why + "\n" + (reason == null || reason.isBlank() ? "" : "network_reason=" + reason.replace("\n", " ") + "\n") + "network_tried=" + LocalDate.now() + "\n";
    }

    /** The same lines read back from a plan, to write them again when the rest of the plan is rewritten. */
    static String netProperties(Map<String, String> m) {
        StringBuilder b = new StringBuilder();
        for (String k : List.of("network", "subnet", "network_why", "network_reason", "network_tried", "network_names")) if (m.containsKey(k)) b.append(k).append('=').append(m.get(k)).append('\n');
        return b.toString();
    }

    /** The network an install's plan says it is on, when it is set up with no way out; null otherwise. */
    static Shut shutOf(Map<String, String> m) { return "shut".equals(m.get("network")) ? Shut.of(m.get("subnet")) : null; }

    /** The plan's lines with the ones about the way out replaced. */
    static void rewriteNet(Path dir, String netLines) throws IOException {
        Path props = dir.resolve("plan.properties");
        String kept = Files.exists(props) ? Files.readString(props, StandardCharsets.UTF_8).replaceAll("(?m)^(network|subnet|network_why|network_reason|network_tried|network_names)=.*\\n?", "") : "";
        Files.writeString(props, kept + (kept.isEmpty() || kept.endsWith("\n") ? "" : "\n") + netLines, StandardCharsets.UTF_8);
    }

    /** The llama.cpp image and the embeddings server's, fetched before the proof when they are not on the machine: a model that waits for an image of several gigabytes would look like one that does not answer. "" when both are there; else what Docker said. */
    static String fetchImages(String build, String embedTag, PrintStream out) throws Exception {
        List<String> images = new ArrayList<>(List.of("ghcr.io/ggml-org/llama.cpp:" + imageOf(build)));
        if (embedTag != null && !embedTag.equals("llama")) images.add(Embed.IMAGE + ":" + embedTag);
        for (String image : images) {
            if (runner.run(List.of("docker", "image", "inspect", "--format", "{{.Id}}", image)).code() == 0) continue;
            out.println("  " + Chrome.now().t("Fetching {0}, the program in a container that Docker runs here. It is several gigabytes.", image));
            Result r = pull(image);
            if (r.code() != 0) return image + (r.out().isBlank() ? "" : ": " + firstLine(r.out()));
        }
        return "";
    }

    /** The embeddings server an install has, read from its files: a Text Embeddings Inference tag, "llama", or null when it has none. */
    static String embedTagOf(Path dir) throws IOException {
        Path script = dir.resolve("run-embed.sh"), cfg = dir.resolve("config.yaml");
        if (!Files.isRegularFile(script) || !Files.isRegularFile(cfg) || !Files.readString(cfg, StandardCharsets.UTF_8).contains("\"" + EMBED_NAME + "\":")) return null;
        Matcher m = Pattern.compile(Pattern.quote(Embed.IMAGE) + ":(\\S+)").matcher(Files.readString(script, StandardCharsets.UTF_8));
        return m.find() ? m.group(1) : "llama";
    }

    /** The build of llama.cpp an install's start script runs, read from the script. */
    static String buildOf(Path dir) throws IOException {
        String run = Files.readString(dir.resolve("run.sh"), StandardCharsets.UTF_8);
        return run.contains(":server-rocm") ? "rocm" : run.contains(":server-vulkan") ? "vulkan" : "cuda";
    }

    /**
     * `model install` given again where this program's own model server already answers (Linux): the install is moved to the way that
     * is wanted now. From the earlier way to no way out, proven, or stepped back to exactly the files it had; from no way out to the
     * earlier way when the setting asks for it. Only the lines that decide the way out change ({@link #toShut}, {@link #toOpen}): the
     * model, its flags and anything the person wrote into the files stay. "" when there is nothing to change: not Linux, not an
     * install of this program's (another program's start script or service is left as it is), or already set up as wanted. Else the
     * model's name; or "!" and why when its model answered neither way ({@link #notAnswering}): the install is left with exactly the
     * files and the plan lines it had.
     */
    static String changeOver(PrintStream out) throws Exception {
        if (os != Os.linux) return "";
        Chrome c = Chrome.now();
        Path dir = dir();
        if (!Files.exists(dir.resolve("plan.properties")) || !Files.exists(dir.resolve("run.sh")) || !Files.exists(dir.resolve("config.yaml"))) return "";
        if (!CONTAINER.equals(containerOf(dir.resolve("run.sh"), null)) || !Files.isRegularFile(unitPath(os))) return "";
        Map<String, String> m = readPlan(dir);
        if (!m.containsKey("name")) return "";
        String name = m.get("name");
        boolean isShut = shutOf(m) != null, wantOpen = openAsked(), proven = m.containsKey("network_tried");
        if (!isShut && wantOpen || isShut && !wantOpen && proven) return "";   // already set up the way that is wanted
        String embedTag = embedTagOf(dir), build = buildOf(dir);
        Map<String, String> earlier = new LinkedHashMap<>();
        for (String f : List.of("config.yaml", "run.sh", "run-embed.sh", "run-guard.sh")) if (Files.isRegularFile(dir.resolve(f))) earlier.put(f, Files.readString(dir.resolve(f), StandardCharsets.UTF_8));
        if (isShut && !wantOpen) {   // set up with no way out by an install that did not get to the end of its proof: proven now, or stepped back
            Map<String, String> back = toOpen(dir, earlier);
            if (back == null || !answersWithin(5)) return "";
            Proof proof = proveOrStepBack(name, embedTag != null, build, dir, back, out);
            if (proof.nowhere() != null) return notAnswering(dir, earlier, m, proof.nowhere());
            rewriteNet(dir, proof.failed() == null ? shutProperties(shutOf(m), true, proof.names()) : openProperties("unproven", proof.failed()));
            return name;
        }
        if (wantOpen) {   // from no way out to the earlier way, on the person's word
            Map<String, String> open = toOpen(dir, earlier);
            if (open == null) { out.println("  " + c.t("The setting {0} is open, but the model server's files in {1} are not as this program wrote them, so they are left as they are. researchzosho model uninstall, then researchzosho model install, sets it up afresh.", settingName(), dir)); return name; }
            writeFiles(dir, open);
            rewriteNet(dir, openProperties("asked", ""));
            restartProxy(dir, unitPath(os), out);
            removeNetwork();
            out.println("  " + c.t("The setting {0} is open, so the model server is set up able to reach the network, as earlier versions did.", settingName()));
            return name;
        }
        String reason = null, folder = null;
        boolean tei = embedTag != null && !embedTag.equals("llama");
        if (tei && (folder = Embed.modelFolder()) == null) {
            try { out.println("  " + c.t("Downloading the embeddings model ({0}, about 1.2 GB) into {1}. It is checked when it is done.", Embed.MODEL, Embed.dir().resolve(Embed.FOLDER))); folder = Embed.fetchModel(); }
            catch (Exception e) { reason = c.t("the files of the embeddings model could not be fetched ({0})", String.valueOf(e.getMessage())); }
        }
        if (reason == null) { String images = fetchImages(build, embedTag, out); if (!images.isEmpty()) reason = c.t("a program it runs could not be fetched ({0})", images); }
        Made made = reason == null ? makeNetwork() : new Made(null, reason);
        Map<String, String> turned = null;
        if (made.shut() != null) {
            Map<String, String> from = new LinkedHashMap<>(earlier);
            String given = folder;
            if (tei) from.computeIfPresent("run-embed.sh", (k, script) -> byFolder(script, given));
            turned = toShut(dir, from, made.shut());
            if (turned == null) { removeNetwork(); made = new Made(null, c.t("its files in {0} are not as this program wrote them", dir)); }
        }
        if (made.shut() == null) {
            rewriteNet(dir, openProperties("unproven", made.why()));
            out.println("  " + c.t("The model server could not be set up with no way out to the network on this machine, because {0}. It stays as it was, able to reach the network. To try again: researchzosho model install", made.why()));
            return name;
        }
        out.println("  " + c.t("Setting the model server of this machine up again with no way out to the network. A model that is loaded now is unloaded for it."));
        writeFiles(dir, turned);
        rewriteNet(dir, shutProperties(made.shut(), false, false));
        restartProxy(dir, unitPath(os), out);
        Proof proof = answersWithin(30) ? proveOrStepBack(name, embedTag != null, build, dir, earlier, out) : stepBackUnanswered(dir, earlier, out);
        if (proof.nowhere() != null) return notAnswering(dir, earlier, m, proof.nowhere());
        rewriteNet(dir, proof.failed() == null ? shutProperties(made.shut(), true, proof.names()) : openProperties("unproven", proof.failed()));
        return name;
    }

    /**
     * `model install` given again to a model server of this program's whose model answers neither with no way out nor the earlier way:
     * the way out was not the cause. The install is the person's, and it stays: its files ({@code had}) and its plan's lines about the
     * way out ({@code m}) are put back as they were. The reason is read as a fresh install reads it ({@link #startOnce}, with the proxy
     * stopped for it and started again after). "!" and the words for "The model could not be set up: …".
     */
    static String notAnswering(Path dir, Map<String, String> had, Map<String, String> m, String asked) throws Exception {
        runner.run(List.of("systemctl", "--user", "stop", proxyUnit()));   // nothing starts the model under its name while it is started once here
        Result said = startOnce(dir);
        writeFiles(dir, had);
        rewriteNet(dir, netProperties(m));
        restartProxy(dir, unitPath(os), new PrintStream(OutputStream.nullOutputStream()));
        Why why = whyNotStarted(said, asked, dir.resolve(START_LOG), m.getOrDefault("gpus", "all"));
        return "!it does not start, because " + why.because() + ". The model server stays set up as it was, and the library's settings are as they were. " + why.then();
    }

    /** The proxy itself did not come back with the new files: the earlier ones are put back and it is started again. */
    static Proof stepBackUnanswered(Path dir, Map<String, String> earlier, PrintStream out) throws Exception {
        Chrome c = Chrome.now();
        String why = c.t("the proxy did not answer at {0}", URL);
        writeFiles(dir, earlier);
        restartProxy(dir, unitPath(os), out);
        removeNetwork();
        out.println("  " + c.t("The model server could not be set up with no way out to the network on this machine, because {0}. It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install", why));
        return Proof.fails(why, "");
    }

    /** The setting's name as a person types it. */
    static String settingName() { return MODEL_NETWORK.replaceFirst("^RESEARCHZOSHO_", "").toLowerCase(Locale.ROOT); }

    /**
     * Whether the model server in this folder is another program's: its start script starts a container that is not this program's.
     * Where CodeZaiku and this program share a home they share this folder, and the one that set the model server up made its start
     * script, its service and its network; this program's plan file beside them does not make it this program's.
     */
    static boolean anotherPrograms(Path dir) {
        String named = containerOf(dir.resolve("run.sh"), null);
        return named != null && !named.equals(CONTAINER);
    }

    /**
     * The network a start script puts its model on when that gives it no way out, read from the script alone: the container is on a
     * network the script makes with {@code --internal}, at a fixed address, and no port of this machine is published. Null otherwise.
     * Both programs write their start scripts so (this program's {@link Shut#said}, CodeZaiku's the same lines).
     */
    static String noWayOutNetwork(String script) {
        if (script == null || script.contains(" -p ")) return null;
        Matcher on = Pattern.compile(" --network (\\S+) --ip \\S+ ").matcher(script);
        if (!on.find()) return null;
        String net = on.group(1);
        return Pattern.compile("(?m)^docker network inspect " + Pattern.quote(net) + " .*docker network create --internal --subnet \\S+ " + Pattern.quote(net) + "\\b").matcher(script).find() ? net : null;
    }

    /**
     * What `model status` says of the way out, in a sentence or two: none, and since when; or that the model server can reach the
     * network, and why: the setting, an install from before 0.8.1, an attempt that did not hold, another program's install; with the
     * command that changes it. Where the server is a plain program (macOS, Windows) it says that.
     */
    static String wayOutSaid() {
        Chrome c = Chrome.now();
        if (os != Os.linux) return c.t("On this system the model server is an ordinary program, not in a container, so nothing keeps it from the network.");
        try {
            Path dir = dir();
            Map<String, String> m = readPlan(dir);
            String again = c.t("researchzosho model install sets it up with no way out.");
            // the start script of what this install serves: the model's, or the guard's where the guard is alone (model install --guard)
            boolean only = "true".equals(m.get("guard_only"));
            Path script = dir.resolve(only ? "run-guard.sh" : "run.sh");
            boolean ours = Files.exists(dir.resolve("plan.properties")) && (only ? GUARD_CONTAINER : CONTAINER).equals(containerOf(script, null)) && Files.isRegularFile(unitPath(os));
            // another program's model server in this folder (CodeZaiku's, where the two share a home): said from its own start script, before
            // anything this program's plan lines say, which that program may have written; and no command of this program's is advised for it
            if (anotherPrograms(dir)) {
                String theirs = noWayOutNetwork(Files.readString(dir.resolve("run.sh"), StandardCharsets.UTF_8));
                return theirs != null ? c.t("Another program set the model server up, and this one leaves it as it is. By its start script the model is on a Docker network of its own ({0}), with no port of this machine published.", theirs)
                                      : c.t("The model server can reach the network: another program set it up, and this one leaves it as it is.");
            }
            Shut shut = shutOf(m);
            if (shut != null) {
                String run = Files.isRegularFile(script) ? Files.readString(script, StandardCharsets.UTF_8) : "";
                Result net = runner.run(List.of("docker", "network", "inspect", NETWORK, "--format", "{{.Internal}}"));
                if (!run.contains("--network " + NETWORK + " ") || (net.code() == 0 && !net.out().strip().equals("true")))
                    return c.t("The model server can reach the network: it was set up with no way out, and its start script or its Docker network ({0}) is no longer as this program made it.", NETWORK) + " " + again;
                if (!m.containsKey("network_tried")) return c.t("The model server is set up with no way out to the network, but setting it up stopped before that was tried. researchzosho model install tries it.");
                String said = c.t("The model server has no way out to the network: its containers are on a Docker network with no route to anything but this machine ({0}). Tried on {1}: the model answered through it, and an outside address could not be reached from inside.", NETWORK, m.get("network_tried"));
                if ("looked-up".equals(m.get("network_names"))) said += " " + c.t("Docker on this machine still looks names up for the model server, which a program could use to send a little information out. Docker 29 does not.");
                if (openAsked()) said += " " + c.t("The setting {0} is open now; researchzosho model install applies it.", settingName());
                return said;
            }
            if (!ours) return c.t("The model server can reach the network: another program set it up, and this one leaves it as it is.");
            if (openAsked()) return c.t("The model server can reach the network, because the setting {0} is open. With it closed or unset, researchzosho model install sets it up with no way out.", settingName());
            String why = m.getOrDefault("network_why", "");
            if (why.equals("unproven")) return c.t("The model server can reach the network: on {0} it could not be set up with no way out, because {1}.", m.getOrDefault("network_tried", "?"), m.getOrDefault("network_reason", "?")) + " " + c.t("researchzosho model install tries again.");
            if (why.equals("asked")) return c.t("The model server can reach the network: the setting {0} was open when it was set up.", settingName()) + " " + again;
            return c.t("The model server can reach the network: a version before 0.8.1 set it up.") + " " + again;
        } catch (Exception e) { return c.t("Whether the model server can reach the network could not be read ({0}).", String.valueOf(e.getMessage())); }
    }

    /** The service, started: systemd --user, launchd, or a logon task plus a start now. "!reason" on failure. */
    static String startService(Os os, Plan p) throws Exception {
        switch (os) {
            case linux -> {
                Result r = runner.run(List.of("systemctl", "--user", "daemon-reload"));
                if (r.code() != 0) return "!systemctl --user daemon-reload: " + r.out();
                r = runner.run(List.of("systemctl", "--user", "enable", "--now", UNIT));
                if (r.code() != 0) return "!systemctl --user enable --now " + UNIT + ": " + r.out();
                lingerOn();
            }
            case macos -> {
                String uid = uid();
                runner.run(List.of("launchctl", "bootout", "gui/" + uid + "/" + LABEL));   // an earlier one, if any
                Result r = runner.run(List.of("launchctl", "bootstrap", "gui/" + uid, p.unit().toString()));
                if (r.code() != 0) return "!launchctl bootstrap: " + r.out();
            }
            case windows -> {
                // the script's path in double quotes, written \" so that they reach schtasks through the JVM's quoting: a user folder may have a space
                String tr = "powershell -NoProfile -ExecutionPolicy Bypass -File \\\"" + p.unit() + "\\\"";
                Result r = runner.run(List.of("schtasks", "/create", "/tn", TASK, "/sc", "onlogon", "/tr", tr, "/f"));
                if (r.code() != 0) return "!schtasks /create: " + r.out();
                detach.start(List.of("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", p.unit().toString()));   // now, not at the next logon
            }
        }
        return "";
    }

    static String uid() {
        try { Result r = runner.run(List.of("id", "-u")); return r.out().strip(); } catch (Exception e) { return "501"; }
    }

    // ---- what an install changes of the machine outside its folder, and puts back ----

    /** Where this program keeps that it turned the person's login linger on: in its home, so that it outlives the model server's folder. */
    static Path lingerKept() { return Config.home().resolve(LINGER_KEPT); }
    static final String LINGER_KEPT = "linger-turned-on";

    /**
     * Login linger on (Linux), so the model server runs from the machine's start and while the person is logged out, as every release
     * has set it. When it was off and this turned it on, that is kept ({@link #lingerKept}), so that it is turned off again when nothing
     * of this program's needs it ({@link #lingerBack}). When it was on already it is the person's, and when it cannot be read it may be:
     * nothing is kept then, and nothing of this program's ever turns it off.
     */
    static void lingerOn() {
        String user = System.getProperty("user.name");
        try {
            Result was = runner.run(List.of("loginctl", "show-user", user, "--property=Linger", "--value"));
            boolean off = was.code() == 0 && was.out().strip().equals("no");
            Result on = runner.run(List.of("loginctl", "enable-linger", user));
            if (off && on.code() == 0) {
                Files.createDirectories(Config.home());
                Files.writeString(lingerKept(), "# ResearchZosho: `researchzosho model install` turned login linger on for " + user + " on " + LocalDate.now()
                        + "; it was off. It is turned off again when the last service of this program's is uninstalled (model, service or helpers).\n", StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { }
    }

    /** What every uninstall of this program's says when it turned login linger off again ({@link #lingerBack(Runner)}): the one sentence. */
    static final String LINGER_OFF = "Login linger, which the model server's install turned on, is off again: no service of this program's is left that needs it.";

    /** {@link #lingerBack(Runner)} for the model server's own uninstall (Linux), through this class's runner. */
    static String lingerBack() { return os == Os.linux ? lingerBack(runner) : ""; }

    /**
     * Login linger off again, when this program turned it on ({@link #lingerOn}: only the model server's install does; the library's own
     * service's install and the helpers' print a hint and leave it as it is) and no service of this program's is set up for this person any
     * more: the model server's, the library's own, the helpers', whichever of their uninstalls removed the last of them; never when it was on
     * before. Each of the three uninstalls calls it on Linux once its own unit files are gone ({@code run}: how that uninstall runs a command),
     * so the rule and its sentence are one. Until 2026-12-04 only `model uninstall` read the record, and linger stayed on when the library's
     * service or the helpers went last. {@link #LINGER_OFF}, or "" when nothing changed; when a service of this program's still runs with
     * linger as it is now, it stays, and so does the record.
     */
    static String lingerBack(Runner run) {
        if (!Files.isRegularFile(lingerKept())) return "";
        try {
            if (!ownUnits().isEmpty()) return "";
            Result r = run.run(List.of("loginctl", "disable-linger", System.getProperty("user.name")));
            if (r.code() != 0) return "";
            Files.deleteIfExists(lingerKept());
            return LINGER_OFF;
        } catch (Exception e) { return ""; }
    }

    /** The services of this program's that are set up for this person (Linux): the names of their unit files in the person's systemd folder. */
    static List<String> ownUnits() throws IOException {
        Path units = unitPath(Os.linux).getParent();
        if (units == null || !Files.isDirectory(units)) return List.of();
        try (Stream<Path> in = Files.list(units)) {
            return in.map(u -> u.getFileName().toString()).filter(n -> n.endsWith(".service") && n.startsWith(Service.NAME)).sorted().toList();
        }
    }

    /** The folders an install made outside its own, one to a line, the deepest first: what uninstall removes again when they are empty. */
    static final String FOLDERS_MADE = "folders-made";

    /**
     * The service's definition written, and each folder made for it outside this program's own kept in {@link #FOLDERS_MADE}: the ones
     * above it that were not there, and on Linux the one systemctl makes when it enables the unit. A folder that was there is not kept.
     */
    static void writeUnit(Path dir, Plan p) throws IOException {
        Path home = Path.of(home()).toAbsolutePath(), unit = p.unit().toAbsolutePath();
        List<String> made = new ArrayList<>();
        if (os == Os.linux && !Files.exists(unit.resolveSibling("default.target.wants"))) made.add(unit.resolveSibling("default.target.wants").toString());
        for (Path f = unit.getParent(); f != null && f.startsWith(home) && !f.equals(home) && !Files.exists(f); f = f.getParent()) made.add(f.toString());
        Files.createDirectories(unit.getParent());
        Files.writeString(unit, p.unitText(), StandardCharsets.UTF_8);
        if (made.isEmpty()) return;
        Path kept = dir.resolve(FOLDERS_MADE);
        List<String> all = new ArrayList<>(made);
        if (Files.isRegularFile(kept)) for (String line : Files.readAllLines(kept, StandardCharsets.UTF_8)) if (!line.isBlank() && !line.startsWith("#") && !all.contains(line.strip())) all.add(line.strip());
        Files.writeString(kept, "# ResearchZosho: the folders `model install` made outside its own; uninstall removes each that is empty then\n" + String.join("\n", all) + "\n", StandardCharsets.UTF_8);
    }

    /** The folders this program's install made ({@link #FOLDERS_MADE}) removed, each when it is empty; one that holds anything stays. */
    static void foldersBack(Path dir) {
        Path kept = dir.resolve(FOLDERS_MADE), home = Path.of(home()).toAbsolutePath();
        try {
            if (!Files.isRegularFile(kept)) return;
            for (String line : Files.readAllLines(kept, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) continue;
                Path f = Path.of(line.strip());
                if (!f.isAbsolute() || !f.normalize().startsWith(home) || f.normalize().equals(home) || !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) continue;
                try (Stream<Path> in = Files.list(f)) { if (in.findAny().isPresent()) continue; }
                Files.deleteIfExists(f);
            }
            Files.deleteIfExists(kept);
        } catch (IOException ignored) { }
    }

    /** The service taken out the platform's own way and its definition deleted, as uninstall takes it: what to say first of a proxy left alone, or "". */
    static String removeService() throws Exception {
        switch (os) {
            case linux -> { runner.run(List.of("systemctl", "--user", "disable", "--now", UNIT)); Files.deleteIfExists(unitPath(os)); runner.run(List.of("systemctl", "--user", "daemon-reload")); }
            case macos -> { runner.run(List.of("launchctl", "bootout", "gui/" + uid() + "/" + LABEL)); Files.deleteIfExists(unitPath(os)); }
            case windows -> { runner.run(List.of("schtasks", "/delete", "/tn", TASK, "/f")); return stopOurProxy(dir()); }
        }
        return "";
    }

    /** What a failed install keeps of its folder: what it downloaded (the proxy's program, llama.cpp's build), the proxy's own log, and what says why it failed. */
    static boolean keptAfterFailure(String name) {
        return List.of("llama-swap", "llama-swap.exe", "LICENSE.md", "README.md", "llama", "llama-swap.log", "llama-swap.err", LAST_TRY, START_LOG).contains(name);
    }

    /** Where a failed install says when it failed and why, for `model status`; and where the model's program's own words are kept. */
    static final String LAST_TRY = "last-try.properties", START_LOG = "model-start.log";

    /**
     * An install that failed, taken out again: nothing of it is left running or set to start. The service goes as uninstall takes it,
     * with the containers and the network of the attempt ({@code made}); login linger and the folders the install made go back as
     * uninstall puts them back; of its own folder only what was downloaded stays, so another try fetches nothing again. The library's
     * settings change only once the model answered, so they are as they were. When the model answered neither way ({@code model} its
     * name, {@code asked} what it answered), it is started once more by its own start script before its files go, and what its program
     * says is the reason ({@link #whyNotStarted}). The words for "The model could not be set up: …": the reason, what stays, what to do.
     */
    static String failed(Path dir, boolean made, String asked, String model, Path models) throws Exception {
        String gpus = planGpus(dir);   // read before the plan goes: the card the reason's numbers are of
        String left = removeService();
        Result said = model == null ? null : startOnce(dir);
        if (os == Os.linux) {
            if (made) removeNetwork();
            else for (String ct : List.of(CONTAINER, EMBED_CONTAINER, GUARD_CONTAINER)) runner.run(List.of("docker", "stop", ct));
        }
        foldersBack(dir);
        lingerBack();
        // the settings this install never changed are as they were; where they point at a model server of this program's set up before it
        // (`model install` given while its proxy did not answer), which goes with this one, they go back as uninstall puts them back
        String restored = settingsBack(dir);
        try (Stream<Path> in = Files.list(dir)) {
            for (Path f : in.toList()) { String n = f.getFileName().toString(); if (ownName(n) && !keptAfterFailure(n) && !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(f); }
        }
        Why why = model == null ? new Why(asked, "To try again: researchzosho model install") : whyNotStarted(said, asked, dir.resolve(START_LOG), gpus);
        String what = model == null ? "the model server" : "the model";
        Files.writeString(dir.resolve(LAST_TRY), "# ResearchZosho: the last `model install` on this machine did not work\nfailed=" + LocalDate.now() + "\nreason=" + (what + " did not start, because " + why.because()).replace("\n", " ") + "\n", StandardCharsets.UTF_8);
        return (left.isEmpty() ? "" : left + " ") + (model == null ? what : "it") + " did not start, because " + why.because() + ". Nothing of the model server is left running or set to start, and "
                + (restored.isEmpty() ? "the library's settings are as they were" : "the library's settings are as they were before a model server was set up here (" + restored.substring(2) + ")")
                + ". The model files in " + models + " stay, so another try does not download them again. " + why.then();
    }

    /** What `model status` says of an install that failed ({@link #LAST_TRY}): when, and why; null when the last one did not fail. */
    static String lastTry() {
        try {
            Path f = dir().resolve(LAST_TRY);
            if (!Files.isRegularFile(f)) return null;
            Map<String, String> m = new HashMap<>();
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) { int eq = line.indexOf('='); if (eq > 0 && !line.startsWith("#")) m.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip()); }
            return "on " + m.getOrDefault("failed", "?") + " `researchzosho model install` did not work: " + m.getOrDefault("reason", "?") + ". researchzosho model install tries again.";
        } catch (IOException e) { return null; }
    }

    /**
     * The model's program started once by its own start script, the proxy stopped, so that its own last words can be read: the proxy
     * keeps them from its log, and the container is started with --rm, so they go with it. Started with no port given ("": Docker picks
     * a free one of the loopback; a start script with no way out uses none). What it said is kept in {@link #START_LOG}. A model that
     * does not stop by itself within the runner's time is stopped. On macOS and Windows, {@link #startServerOnce}. Null where there is no
     * start script (a guard alone).
     */
    static Result startOnce(Path dir) throws Exception {
        if (os != Os.linux) return startServerOnce(dir);
        Path run = dir.resolve("run.sh");
        if (!Files.isRegularFile(run)) return null;
        Result r = runner.run(List.of(run.toString(), ""));
        runner.run(List.of("docker", "stop", CONTAINER));
        Files.writeString(dir.resolve(START_LOG), r.out() == null ? "" : r.out(), StandardCharsets.UTF_8);
        return r;
    }

    /**
     * On macOS and Windows the model's server is a program the proxy starts by the command in its config (the model's entry, the first):
     * that command run once by the installer, with the proxy's service taken out before ({@link #failed}), so that the program's own words
     * can be read; they are kept in {@link #START_LOG}. A program still loading when the runner's time is up is stopped. Only an install
     * whose model did not answer pays for it. Null when the config names no command, or the command could not be started at all (then
     * what the proxy answered is the reason).
     *
     * <p>It listens on a port nothing holds ({@link #oncePort}), and is started once the servers the proxy had started have let go of
     * theirs ({@link #lettingGo}). Seen on a Mac on 2026-12-05, with a model file that could not load: started on the port the proxy
     * gives first, 32 ms after the proxy was taken out, it met "couldn't bind HTTP server socket", and the install said it did not
     * recognise the reason, where the reason was the file. A server still letting go also still holds its memory, and a second load
     * beside it could run out of it and be read as the reason.
     */
    static Result startServerOnce(Path dir) throws Exception {
        Path cfg = dir.resolve("config.yaml");
        if (!Files.isRegularFile(cfg)) return null;
        String y = Files.readString(cfg, StandardCharsets.UTF_8);
        Matcher cmd = Pattern.compile("(?m)^    cmd: (.+)$").matcher(y), port = Pattern.compile("(?m)^startPort: (\\d+)\\s*$").matcher(y);
        if (!cmd.find()) return null;
        int first = port.find() ? Integer.parseInt(port.group(1)) : PORT == 8211 ? 10001 : PORT + 1;
        lettingGo(first);
        boolean standIn = runner != REAL_RUNNER && oncePort == FREE_PORT;   // a test's machine has no ports: the proxy's first, as its config says
        int free = standIn ? -1 : oncePort.getAsInt();
        List<String> words = commandWords(cmd.group(1).strip().replace("${PORT}", String.valueOf(free > 0 ? free : first)), os);
        Result r;
        if (words.isEmpty()) return null;
        try { r = runner.run(words); } catch (IOException | RuntimeException e) { return null; }   // a command the system would not start, or would not take as written
        Files.writeString(dir.resolve(START_LOG), r.out() == null ? "" : r.out(), StandardCharsets.UTF_8);
        return r;
    }

    /** A port of this machine's loopback that nothing listens on now; -1 when none can be had. */
    static final IntSupplier FREE_PORT = () -> {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { return s.getLocalPort(); } catch (IOException e) { return -1; }
    };
    /** The port the one start of the model's program listens on ({@link #startServerOnce}); a test hands in its own. */
    static volatile IntSupplier oncePort = FREE_PORT;

    /** Whether a port of this machine's loopback is held now: it cannot be taken. Nothing is connected to. */
    static final IntPredicate LISTENS = p -> {
        try (ServerSocket s = new ServerSocket(p, 1, InetAddress.getLoopbackAddress())) { return false; } catch (IOException e) { return true; }
    };
    /** How {@link #lettingGo} looks at a port; a test hands in its own. */
    static volatile IntPredicate listens = LISTENS;
    /** How many ports the proxy gives from its first: the model's, the embeddings server's and the guard's. */
    static final int PROXY_PORTS = 3;
    /** How many times {@link #lettingGo} looks, a quarter of a second apart at most: ten seconds. */
    static final int LETTING_GO_LOOKS = 40;

    /**
     * Waits until the servers the proxy had started have gone: nothing holds the ports it gives them ({@code first} and the next
     * ones), ten seconds at most. The proxy is taken out a moment before, and a server it had started may take that moment to stop.
     */
    static void lettingGo(int first) throws InterruptedException {
        if (runner != REAL_RUNNER && listens == LISTENS) return;   // a test's machine has no ports
        for (int look = 0; look < LETTING_GO_LOOKS; look++) {
            boolean any = false;
            for (int p = first; p < first + PROXY_PORTS && !any; p++) any = listens.test(p);
            if (!any) return;
            Thread.sleep(Math.min(SECOND_MS, 250));
        }
    }

    /**
     * A command as a config of this program's holds it, in its words: split at the spaces outside quotes. On macOS a word in single quotes
     * ('{"k":"v"}', the form {@link #serverArgs} writes there) loses them, as a shell reading it would take them off; on Windows a word in
     * double quotes ("{\"k\":\"v\"}", {@link #windowsQuoted}) is kept as written, quotes and all: the program reads its own command line
     * there, and a word that is quoted already is passed on as it is.
     */
    static List<String> commandWords(String line, Os os) {
        List<String> words = new ArrayList<>();
        StringBuilder w = new StringBuilder();
        boolean any = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == ' ' || ch == '\t') { if (any) { words.add(w.toString()); w.setLength(0); any = false; } continue; }
            any = true;
            if (ch == '\'' && os != Os.windows) {
                int end = line.indexOf('\'', i + 1);
                if (end < 0) end = line.length();
                w.append(line, i + 1, end);
                i = end;
            } else if (ch == '"') {
                int j = i + 1;
                StringBuilder quoted = new StringBuilder();
                while (j < line.length() && line.charAt(j) != '"') {
                    if (line.charAt(j) == '\\' && j + 1 < line.length()) { quoted.append(line, j, j + 2); j += 2; }
                    else quoted.append(line.charAt(j++));
                }
                w.append(os == Os.windows ? "\"" + quoted + "\"" : quoted.toString().replace("\\\"", "\"").replace("\\\\", "\\"));
                i = j;
            } else w.append(ch);
        }
        if (any) words.add(w.toString());
        return words;
    }

    /** Why a model did not start, in words that follow "because", and what the person can do, in a sentence of its own. */
    record Why(String because, String then) { }

    /** What llama.cpp says when the card's memory runs out: CUDA's, ROCm's (HIP), Vulkan's, and its own words for a buffer it could not have. */
    static final Pattern NO_ROOM = Pattern.compile("(?i)cudaMalloc failed|out of memory|failed to allocate|hipMalloc failed|ErrorOutOfDeviceMemory|unable to allocate");
    /** What it says when the model's file is not there or cannot be read as one. */
    static final Pattern NO_FILE = Pattern.compile("(?i)failed to open|no such file|invalid magic|failed to read|error loading model");
    /** What it, or Docker, says when the container sees no card. */
    static final Pattern NO_CARD = Pattern.compile("(?i)no CUDA-capable device|could not select device driver|nvidia-container-cli|failed to initialize NVML|CUDA driver version is insufficient|no usable GPU|No devices found|ggml_cuda_init: failed");

    /**
     * The reason in the model's program's own words ({@code said}, from {@link #startOnce}), said for a person: the card's memory first,
     * with how much the card has and how much of it is free now; then the file, then the card unseen from the container. A reason this
     * program does not know is said as unknown, with the last line quoted and where the rest is ({@code log}). {@code asked}: what the
     * proxy answered, said when the program could not be read or did not stop by itself.
     */
    static Why whyNotStarted(Result said, String asked, Path log) { return whyNotStarted(said, asked, log, "all"); }

    /** The same, with the numbers of the card `--gpu` named ({@code gpus}, {@link #card}). */
    static Why whyNotStarted(Result said, String asked, Path log, String gpus) {
        String again = "To try again: researchzosho model install", unanswered = "it did not answer when it was asked (" + asked + ")";
        if (said == null) return new Why(unanswered, again);
        if (said.code() < 0) return new Why(unanswered + ", and started once more by itself it was still loading after " + COMMAND_SECONDS + " seconds: it may only be slow to load", again);
        List<String> lines = said.out() == null ? List.of() : said.out().lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        String room = matching(lines, NO_ROOM), file = matching(lines, NO_FILE), card = matching(lines, NO_CARD);
        // a container that sees no card is the cause before anything else: its program goes on without one, and what fails after follows from it
        if (card != null && os == Os.linux) return new Why("the model's program could not use the graphics card from inside its container (" + card + "), so Docker does not pass the card to it: the card's driver, or Docker's runtime for it, is not working",
                "To try again once the card works in Docker: researchzosho model install");
        // macOS and Windows run it as a plain program, with no container between it and the card
        if (card != null) return new Why("the model's program found no graphics card it can use (" + card + "): the card's driver is not working", "To try again once the card works: researchzosho model install");
        if (room != null && os == Os.macos)   // a Mac has no card of its own: its graphics use a share of its memory
            return new Why("it does not fit in the memory this Mac lets its graphics use (about " + gb(budgetGb()) + " GB), and the model's program ran out of it while it started (" + room + ")",
                    "To try again when more of the memory is free: researchzosho model install. To use a model that runs on another machine instead: researchzosho model use <its address>");
        if (room != null) {
            double total = budgetGb(gpus), free = gpuFreeGb(gpus);
            String card2 = gpu().kind() == Gpu.Kind.nvidia ? "the card has " + gb(total) + " GB, " + gb(free) + " GB of it free now" : "the card has about " + gb(total) + " GB for it";
            return new Why("it does not fit in the graphics card's memory: " + card2 + ", and the model's program ran out of it while it started (" + room + ")",
                    "To try again when more of the card is free: researchzosho model install. To use a model that runs on another machine instead: researchzosho model use <its address>");
        }
        if (file != null) return new Why("the model's program could not read the model file (" + file + "). It may have been moved, deleted or not fully downloaded", again + " (it downloads the file again when it is not there)");
        String last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
        return new Why(last == null ? unanswered + ", and started once more by itself it stopped without a word" : "of something this program does not recognise: the last thing the model's program said was \"" + firstLine(last) + "\", and all it said is in " + log, again);
    }

    /** The first line that says {@code p}, without llama.cpp's mark of its level and the name of the step that said it; null when none does. */
    static String matching(List<String> lines, Pattern p) {
        for (String l : lines) if (p.matcher(l).find()) return firstLine(unmarked(l).replaceFirst("^[A-Za-z_][\\w.]*:\\s+", ""));
        return null;
    }

    /** A line of llama.cpp's without the time it puts first and the mark of its level ("0.00.068.467 E ", seen on a Mac on 2026-12-05; "E " alone before). */
    static String unmarked(String line) { return line.replaceFirst("^(?:\\d+\\.\\d+\\.\\d+\\.\\d+\\s+)?[EWID]\\s+", ""); }

    static String gb(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.1f", v); }

    /** Unpack an archive into {@code into}: a tarball, or a zip through the same tar on Windows and macOS. */
    static String unpack(Path archive, Path into, boolean stripTop) throws Exception {
        Files.createDirectories(into);
        List<String> cmd = new ArrayList<>(List.of(os == Os.windows ? "tar.exe" : "tar", archive.toString().endsWith(".zip") ? "-xf" : "-xzf", archive.toString(), "-C", into.toString()));
        if (stripTop) cmd.add("--strip-components=1");
        Result r = runner.run(cmd);
        return r.code() == 0 ? "" : "!could not unpack " + archive.getFileName() + ": " + r.out();
    }

    /**
     * Install: returns the model's name, or "!reason". {@code file} names a model file already on disk (any GGUF) instead of
     * the measured row's; {@code gpus} is "all" or a device index (Linux); {@code share} listens on every interface so other
     * machines can use this card.
     */
    public static String install(Path file, String gpus, int idleMinutes, boolean share, PrintStream out) { return install(file, null, gpus, idleMinutes, share, true, out); }

    static String install(Path file, Row named, String gpus, int idleMinutes, boolean share, PrintStream out) { return install(file, named, gpus, idleMinutes, share, true, out); }

    /**
     * {@code named}: the row the person asked for by name (`model switch <name>`); null takes the one this machine is suggested.
     * {@code own}: install a model of the library's own even when another program's server on this machine already serves a
     * measured one; without it, and with no file or row named, the library uses that server and downloads nothing.
     */
    static String install(Path file, Row named, String gpus, int idleMinutes, boolean share, boolean own, PrintStream out) {
        try {
            // an install of an earlier release whose model never answered and fits this card at no setting: `model install` given again takes it
            // out and chooses afresh (an upgrade sets the same model up again at a setting the card holds, when there is one: resizeRule)
            Row stale = health.test(URL) && file == null && named == null ? neverAnswered(dir()) : null;
            String staleOn = stale == null ? "all" : planGpus(dir());   // the card the stale install is on
            boolean afresh = stale != null && besideItsEmbed(baseRow(stale.name()), staleOn) == null && suggested(null, gpus) != null;
            if (afresh) {
                out.println("  " + staleSaid(stale, staleOn) + " It fits this card at no setting, so it is taken out, and the model this card holds is set up instead.");
                String gone = uninstall(true);
                if (gone.startsWith("!")) return gone;
            }
            if (!afresh && health.test(URL)) {
                String up = upgrade(out, true, true);   // the guard tried again too, whatever was decided before
                if (up.startsWith("!")) return up;
                // this program's own install on Linux, set up the other way than the one wanted now: it changes over, proven or stepped back (0.8.1)
                String over = changeOver(out);
                if (over.startsWith("!")) return over;   // its model answers neither way: the library is not pointed at it
                if (over.isEmpty()) out.println("  A model server already answers at " + URL + " on this machine, so the library uses that one and does not install another.");
                Config.set("RESEARCHZOSHO_DRIVE", URL);
                return !up.isEmpty() ? up : !over.isEmpty() ? over : "local-model";
            }
            Shared there = own || file != null || named != null ? null : shared();
            if (there != null) return useShared(there, out);
            String why = unsupported();
            if (why != null) return "!" + why;
            // the card `--gpu` names is one nvidia-smi lists, or nothing is set up
            String noCard = cardMissing(gpus);
            if (noCard != null) return "!" + noCard;
            // a measured model at the largest setting the free memory of the card it is for holds; a file the person names is started as before (its size is not known)
            Fit fit = null;
            Row row;
            if (file != null) {
                row = rowBefore(budgetGb(gpus), ramGb());
                if (row == null) return "!about " + (int) budgetGb(gpus) + " GB for the model; the smallest measured model wants 2 GB";
            } else {
                fit = suggested(named, gpus);
                if (fit == null) return "!" + noneFitsSaid(named, gpus);   // a share of RAM too small for every row is refused by unsupported, as before
                row = fit.row();
                String said = fit.asBefore() ? "" : fitSaid(fit, gpus);
                if (!said.isEmpty()) out.println("  " + said);
            }
            String chosen = file != null || named != null ? "yours" : "suggested";
            Path modelFile;
            if (file != null) {
                if (!Files.isRegularFile(file)) return "!no such file: " + file;
                modelFile = file.toAbsolutePath();
                row = new Row(stem(file.getFileName().toString()), 0, "", file.getFileName().toString(), "", row.ctx(), row.parallel(), "");
            } else {
                Files.createDirectories(modelsDir());
                modelFile = modelsDir().resolve(row.file());
                // a file at the model's name that is not the pinned one (by its size) is not taken for the model: said, and left as it is
                String inTheWay = notThePinned(modelFile);
                if (inTheWay != null) return "!" + inTheWay;
                if (!Files.isRegularFile(modelFile)) {
                    out.println("  Downloading the model " + row.file() + sizeNote(row) + " into " + modelsDir() + ". This is a large file and can take a while; it is checked when it is done.");
                    fetchChecked(row.url(), modelFile, out);
                } else out.println("  The model " + row.file() + " is already in " + modelsDir() + ", so it is not downloaded again.");
                // the file that lets this model read pictures (a photographed page, a scanned PDF); without it the model reads text only
                Path vision = visionFile(row, modelFile);
                Pin pin = VISION.get(row.name());
                if (pin != null && Files.isRegularFile(vision) && recordedSize(vision) > 0 && Files.size(vision) != recordedSize(vision)) {   // a name only this install gives: a stopped download of an earlier release
                    out.println("  " + vision.getFileName() + " is not the file this version installs, so it is removed and downloaded again.");
                    Files.delete(vision);
                }
                if (pin != null && !Files.isRegularFile(vision)) {
                    out.println("  Downloading " + vision.getFileName() + " (about 1 GB). With it the model can read pictures, such as scanned pages and photographs.");
                    try { fetchChecked(row.visionUrl(), vision, out); }
                    catch (Exception e) { out.println("  That download failed (" + e.getMessage() + "). The model is installed and reads text, but it cannot read pictures yet. To try the download again, give the same command again."); }
                }
            }
            Path dir = dir();
            Files.createDirectories(dir);
            String fetchedTools = fetchTools(dir, out);
            if (!fetchedTools.isEmpty()) return fetchedTools;
            // what the drive and the embedder were, so uninstall can put them back (a working address on another machine, say)
            String before = Config.get("RESEARCHZOSHO_DRIVE"), beforeModel = Config.get("RESEARCHZOSHO_MODEL"), beforeEmbed = Config.stored("RESEARCHZOSHO_EMBED");   // the file, not the environment
            if (!Files.exists(dir.resolve("previous")))
                Files.writeString(dir.resolve("previous"), (before == null ? "" : before) + "\n" + (beforeModel == null ? "" : beforeModel) + "\n" + (beforeEmbed == null ? "" : beforeEmbed) + "\n", StandardCharsets.UTF_8);
            // the embeddings server beside the model, unless it gave way to the model on this card (suggested): then none, and the plan says why
            boolean embedGaveWay = fit != null && !fit.embeds() && embedTagFor(os) != null;
            String embedTag = embedGaveWay ? null : embedTagFor(os);
            if ("llama".equals(embedTag)) {
                // the embeddings model for llama.cpp (its own build on macOS and Windows, its container on a Linux box with an AMD or Intel GPU); the TEI container fetches its own copy from Hugging Face
                Path ef = modelFile.getParent().resolve(EMBED_FILE);
                String efInTheWay = notThePinned(ef);
                if (efInTheWay != null) return "!" + efInTheWay;
                if (!Files.isRegularFile(ef)) { out.println("  Downloading " + EMBED_FILE + " (about 0.6 GB) into " + modelFile.getParent() + "."); fetchChecked(EMBED_URL, ef, out); }
            }
            // the guard beside the model, when the card has room for it (said either way) and page_guard_drive is not off
            boolean fits = !PageGuard.off() && (fit != null ? guardFits(fit) : guardOn(row, true, gpus) != null), guard = fits;
            if (!PageGuard.off() && !fits) out.println("  " + noRoomSaid());
            if (guard) { String g = fetchGuard(modelFile.toAbsolutePath().getParent(), out); if (!g.isEmpty()) { out.println("  " + g); guard = false; } }
            Chrome c = Chrome.now();
            String build = os == Os.linux ? gpu().build() : "";
            boolean tei = os == Os.linux && embedTag != null && !embedTag.equals("llama"), embedLater = false;
            // the way out (0.8.1): on Linux the containers get none, unless the setting asks for the earlier way or something stands in the way of the proof
            Shut shut = null;
            String openWhy = null, reason = null;
            if (os == Os.linux) {
                if (openAsked()) openWhy = "asked";
                else {
                    String images = fetchImages(build, embedTag, out);
                    Made made = images.isEmpty() ? makeNetwork() : new Made(null, c.t("a program it runs could not be fetched ({0})", images));
                    shut = made.shut();
                    if (shut == null) { openWhy = "unproven"; reason = made.why(); }
                }
            }
            // Text Embeddings Inference reads its model from a folder, fetched here and checked, so it asks nobody for it at its starts
            String folder = null;
            if (tei) {
                Files.createDirectories(Embed.dir());
                folder = Embed.modelFolder();
                if (folder == null) {
                    out.println("  " + c.t("Downloading the embeddings model ({0}, about 1.2 GB) into {1}. It is checked when it is done.", Embed.MODEL, Embed.dir().resolve(Embed.FOLDER)));
                    try { folder = Embed.fetchModel(); }
                    catch (Exception e) {
                        // with no way out the server cannot fetch its model itself: it is left out now and added at a later start of the service; the earlier way lets it fetch
                        if (shut != null) { embedTag = null; embedLater = true; }
                        out.println("  " + (shut != null ? c.t("That download failed ({0}). The model is installed and answers; search by meaning is off until the embeddings model is fetched, which the library tries again each time its service starts.", String.valueOf(e.getMessage()))
                                                         : c.t("That download failed ({0}). The embeddings server fetches its model itself the first time it starts.", String.valueOf(e.getMessage()))));
                    }
                }
            }
            String placement = fit == null ? null : fit.placement();
            Plan earlier = plan(os, row, modelFile, dir, unitPath(os), gpus, idleMinutes, share, embedTag, build, null, folder, guard, placement);
            Plan p = shut == null ? earlier : plan(os, row, modelFile, dir, unitPath(os), gpus, idleMinutes, share, embedTag, build, shut, folder, guard, placement);
            String planLines = planProperties(row, modelFile, gpus, idleMinutes, share) + "chosen=" + chosen + "\n" + idleChosen(idleMinutes) + (fit == null || fit.asBefore() ? "" : sizeLines(fit.placement(), embedGaveWay));
            Files.writeString(dir.resolve("plan.properties"), planLines + (os != Os.linux ? "" : shut != null ? shutProperties(shut, false, false) : openProperties(openWhy, reason)), StandardCharsets.UTF_8);
            if (guard) recordGuard(dir, "added", ""); else if (!PageGuard.off() && !fits) recordGuard(dir, "no-room", "");
            return installed(row, modelFile, dir, p, earlier, shut, openWhy, reason, tei, folder, embedLater, idleMinutes, build, guard, out);
        } catch (Exception e) {
            return "!" + e.getMessage();
        }
    }

    /** The proxy (llama-swap) fetched and checked when it is not in {@code dir}, and llama.cpp's own build on macOS (Metal) and Windows (Vulkan). "" when both are there; else "!why". */
    static String fetchTools(Path dir, PrintStream out) throws Exception {
            // the proxy
            Path swap = dir.resolve(os == Os.windows ? "llama-swap.exe" : "llama-swap");
            if (!Files.exists(swap)) {
                String asset = "llama-swap_" + SWAP_VERSION + "_" + (os == Os.macos ? "darwin" : os.name()) + "_" + arch() + (os == Os.windows ? ".zip" : ".tar.gz");
                out.println("  Fetching llama-swap " + SWAP_VERSION + ", the small program that starts the model when something needs it and stops it when nothing does.");
                Path a = dir.resolve(asset);
                fetchChecked("https://github.com/mostlygeek/llama-swap/releases/download/v" + SWAP_VERSION + "/" + asset, a);
                String u = unpack(a, dir, false);
                if (!u.isEmpty()) return u;
                Files.deleteIfExists(a);
                swap.toFile().setExecutable(true);
            }
            // the server: llama.cpp's own build on macOS (Metal) and Windows (Vulkan); the container on Linux
            if (os != Os.linux) {
                Path server = dir.resolve("llama").resolve(os == Os.windows ? "llama-server.exe" : "llama-server");
                if (!Files.exists(server)) {
                    String asset = os == Os.macos ? "llama-" + LLAMA_BUILD + "-bin-macos-" + (arch().equals("arm64") ? "arm64" : "x64") + ".tar.gz"
                                                  : "llama-" + LLAMA_BUILD + "-bin-win-vulkan-x64.zip";
                    out.println("  Fetching llama.cpp " + LLAMA_BUILD + ", the program that runs the model, in its version for " + backend() + ".");
                    Path a = dir.resolve(asset);
                    fetchChecked("https://github.com/ggml-org/llama.cpp/releases/download/" + LLAMA_BUILD + "/" + asset, a);
                    String u = unpack(a, dir.resolve("llama"), os == Os.macos);   // the macOS tarball has one top folder; the zip is flat
                    if (!u.isEmpty()) return u;
                    Files.deleteIfExists(a);
                    if (os == Os.macos) server.toFile().setExecutable(true);
                }
            }
            return "";
    }

    /**
     * The rest of an install, once its files are planned: written, started, proven, and said. The model's name, or "!why". An install
     * that fails here (the service does not start, the proxy does not answer, the model answers neither with no way out nor the earlier
     * way) is taken out again ({@link #failed}): it leaves nothing running or set to start, and the library's settings, which change only
     * once the model answered, are as they were.
     */
    static String installed(Row row, Path modelFile, Path dir, Plan p, Plan earlier, Shut shut, String openWhy, String reason, boolean tei, String folder, boolean embedLater, int idleMinutes, String build, boolean guard, PrintStream out) throws Exception {
            Chrome c = Chrome.now();
            boolean made = shut != null;   // the network of this attempt, taken away with it when it fails
            Path models = modelFile.toAbsolutePath().getParent();
            writeFiles(dir, filesOf(p));
            writeUnit(dir, p);
            String s = startService(os, p);
            if (!s.isEmpty()) return "!" + failed(dir, made, firstLine(s.substring(1)), null, models);
            if (!answersWithin(30)) {
                String silent = "the proxy did not answer at " + URL + " within 30 s (its log: " + logHint() + ")";
                if (shut == null) return "!" + failed(dir, made, silent, null, models);
                Proof unanswered = stepBackUnanswered(dir, filesOf(earlier), out);   // the earlier way's files; when the proxy stays silent with them too, the fault is not the arrangement's
                rewriteNet(dir, openProperties("unproven", unanswered.failed()));
                if (!answersWithin(30)) return "!" + failed(dir, made, silent, null, models);
                shut = null;
            }
            if (os == Os.linux && openWhy != null)
                out.println("  " + (openWhy.equals("asked") ? c.t("The setting {0} is open, so the model server is set up able to reach the network, as earlier versions did.", settingName())
                        : c.t("The model server could not be set up with no way out to the network on this machine, because {0}. It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install", reason)));
            if (shut != null) {
                Proof proof = proveOrStepBack(row.name(), p.embeds(), build, dir, filesOf(earlier), out);
                // the model answered neither way: the way out was not the cause, and nothing of this install stays set up
                if (proof.nowhere() != null) return "!" + failed(dir, made, proof.nowhere(), row.name(), models);
                rewriteNet(dir, proof.failed() == null ? shutProperties(shut, true, proof.names()) : openProperties("unproven", proof.failed()));
            } else {
                // macOS, Windows, a Linux install set up able to reach the network: nothing proves a way out, and the model is asked all the same
                // (until 2026-12-04 nothing asked here, and "Done" was said of a model that could not load); one that does not answer is a failed install
                String silent = firstAnswer(row.name(), out);
                if (silent != null) return "!" + failed(dir, made, silent, row.name(), models);
            }
            Files.deleteIfExists(dir.resolve(LAST_TRY)); Files.deleteIfExists(dir.resolve(START_LOG));   // what an earlier try that failed left
            Config.set("RESEARCHZOSHO_DRIVE", URL);
            Config.set("RESEARCHZOSHO_MODEL", row.name());
            out.println("  Done. The model starts by itself at " + URL + " when the library needs it (it runs on " + backend() + "), and stops again after " + idleMinutes + " minutes with nothing to do, so it only uses the machine while it works. The library is set to use it.");
            if (p.embeds()) {
                Config.set("RESEARCHZOSHO_EMBED", URL);
                out.println("  The embeddings server (" + Embed.MODEL + ") comes up at the same address beside it and stays; search by meaning is on"
                        + (tei && folder == null ? " (the model downloads once, about 1.2 GB, on the first search)" : "") + ". `researchzosho rebuild` indexes what is already on the shelves with it.");
            } else if (!embedLater) {
                out.println("  The embeddings server (which lets the library search by meaning) is not installed, because " + embedWhyNot(dir) + ". The library searches by words instead. If another machine runs one, point the setting RESEARCHZOSHO_EMBED at it.");
            }
            if (guard) {   // the guard beside the model, said; then proven with the model loaded beside it, or taken out again
                out.println("  " + addedSaid(false));
                GuardFound.forget();
                settleGuard(dir, row.name(), out);
            }
            return row.name();
    }

    /**
     * The model asked for a first answer through the proxy, where no proof of the way out asks it ({@link #prove}): said first, since the
     * first load of a large model takes minutes. When it answers, the card is let go again, as an install has always left it; that is all a
     * working install pays: the one request. Null when it answered; else what the proxy answered, for the reason ({@link #failed}).
     */
    static String firstAnswer(String model, PrintStream out) {
        if (runner != REAL_RUNNER && asker == REAL_ASKER) throw new IllegalStateException("a test that stands in for the machine has to stand in for the model's answers too (ModelServer.asker)");
        out.println("  Asking the model for a first answer, to see that it works. The model is loaded for this, which can take a few minutes with a large one.");
        String a = asker.complete(URL, model, PROOF_SECONDS);
        if (a.startsWith("!")) return a.substring(1);
        asker.rest(URL);
        return null;
    }

    /** Point the library at another program's server that serves a measured model, and say what that means. */
    static String useShared(Shared s, PrintStream out) throws IOException {
        out.println("  Another program already runs a model server on this machine, at " + s.base() + ", with the model " + s.model()
                + (s.model().equals(s.row().name()) ? "" : " (" + s.row().name() + ")") + ", one of the models ResearchZosho is measured with."
                + " The library uses that server, so nothing is downloaded and the model is in memory once for every program that uses it.");
        Row suggested = null;
        try { if (unsupported() == null) { Fit f = suggested(null); suggested = f == null ? null : baseRow(f.row().name()); } } catch (Exception ignored) { }
        if (suggested != null && ROWS.indexOf(suggested) < ROWS.indexOf(s.row()))
            out.println("  This machine could run " + suggested.name() + ", which did better in ResearchZosho's measurements. To install it as the library's own model beside the other one: researchzosho model install --own");
        else out.println("  To install a model of the library's own instead: researchzosho model install --own");
        String embed = Config.get("RESEARCHZOSHO_EMBED");
        if (embed == null || embed.isBlank() || embed.equalsIgnoreCase("off") || embed.equalsIgnoreCase("none"))
            out.println("  The library searches by words. Searching by meaning needs an embeddings server, which comes with a model of the library's own; the setting RESEARCHZOSHO_EMBED can also point at one that runs elsewhere.");
        Config.set("RESEARCHZOSHO_DRIVE", s.base());
        Config.set("RESEARCHZOSHO_MODEL", s.model());
        return s.model();
    }

    static String logHint() {
        return switch (os) { case linux -> "journalctl --user -u " + proxyUnit(); case macos, windows -> dir().resolve("llama-swap.log").toString(); };
    }

    /** One file a download of this program takes by a pin, for the release's check: what it is, its address, its sha256 and its size. */
    record Pinned(String what, String url, String sha256, long bytes) {
        /** The same file on main, for one on Hugging Face pinned at a revision: where the check learns that a newer file is out. Null elsewhere. */
        String mainUrl() {
            Matcher m = AT_REVISION.matcher(url);
            return url.startsWith(HUGGING_FACE + "/") && m.find() ? url.substring(0, m.start()) + "/resolve/main/" + url.substring(m.end()) : null;
        }
    }

    /** The part of a Hugging Face address that names a revision (a commit). */
    static final Pattern AT_REVISION = Pattern.compile("/resolve/[0-9a-f]{40}/");

    /**
     * Every file a download of this program takes by a pin: each row's model file and picture file, the embeddings model in both its
     * forms, and the comic helper's models, fonts and word lists (its manifest). The builds of llama-swap and llama.cpp are pinned by
     * their release and checked from GitHub's listing ({@link #check}).
     */
    static List<Pinned> pinnedFiles() {
        List<Pinned> out = new ArrayList<>();
        for (Row r : ROWS) {
            out.add(new Pinned(r.name(), r.url(), r.sha256(), r.bytes()));
            Pin v = VISION.get(r.name());
            if (v != null) out.add(new Pinned(r.name() + ", its picture file", r.visionUrl(), v.sha256(), v.bytes()));
        }
        out.add(new Pinned("the embeddings model for llama.cpp", EMBED_URL, EMBED_SHA256, EMBED_BYTES));
        out.add(new Pinned("the guard model", GUARD_URL, GUARD_SHA256, GUARD_BYTES));
        for (var f : Embed.FILES.entrySet()) out.add(new Pinned("the embeddings model for Text Embeddings Inference", Embed.fileUrl(f.getKey()), f.getValue(), Embed.SIZES.get(f.getKey())));
        try (InputStream in = ModelServer.class.getResourceAsStream(ComicHelper.RESOURCES + ComicHelper.MANIFEST)) {
            for (JsonNode m : JSON.readTree(in).path("models"))
                for (JsonNode f : m.path("files")) out.add(new Pinned("the comic helper's " + m.path("name").asText(), f.path("url").asText(), f.path("sha256").asText(), f.path("size").asLong()));
        } catch (IOException | RuntimeException e) { throw new IllegalStateException("the comic helper's manifest could not be read: " + e.getMessage(), e); }
        return out;
    }

    /** A release of a pinned build: GitHub's listing of it (each asset with the sha256 GitHub gives it) and the assets this program fetches from it. */
    record Build(String listing, String downloads, List<String> assets) { }

    static List<Build> pinnedBuilds() {
        List<String> swap = new ArrayList<>(), llama = new ArrayList<>();
        for (String a : new String[]{"linux_amd64.tar.gz", "linux_arm64.tar.gz", "darwin_arm64.tar.gz", "darwin_amd64.tar.gz", "windows_amd64.zip"}) swap.add("llama-swap_" + SWAP_VERSION + "_" + a);
        for (String a : new String[]{"macos-arm64.tar.gz", "macos-x64.tar.gz", "win-vulkan-x64.zip"}) llama.add("llama-" + LLAMA_BUILD + "-bin-" + a);
        return List.of(new Build("https://api.github.com/repos/mostlygeek/llama-swap/releases/tags/v" + SWAP_VERSION, "https://github.com/mostlygeek/llama-swap/releases/download/v" + SWAP_VERSION + "/", swap),
                new Build("https://api.github.com/repos/ggml-org/llama.cpp/releases/tags/" + LLAMA_BUILD, "https://github.com/ggml-org/llama.cpp/releases/download/" + LLAMA_BUILD + "/", llama));
    }

    /** The name the release's check gives itself: a plain public request, the program's name and nothing of the machine or the person. */
    static final String CHECK_AGENT = "researchzosho.org release check (https://researchzosho.org)";
    private static final HttpClient CHECK_HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build());

    /** What one request answered: the last response's status (0: none, {@code error} says why), the first response's headers (Hugging Face names a file's sha256 and size there), the last one's, and the body when it was asked for. */
    record Asked(int status, HttpHeaders first, HttpHeaders last, byte[] body, String error) {
        String linked(String which) { return first == null ? "" : first.firstValue("x-linked-" + which).orElse("").replace("\"", "").strip(); }
        String said() { return status == 0 ? "no answer (" + error + ")" : String.valueOf(status); }
    }

    /** A HEAD of {@code url} (a GET when {@code body}), redirects followed, asked again on a 429 up to three times in all. */
    static Asked ask(String url, boolean body) {
        Asked got = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) { try { Thread.sleep(checkBackoffMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; } }
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(reach.apply(url))).timeout(Duration.ofSeconds(60)).header("User-Agent", CHECK_AGENT);
                HttpResponse<byte[]> r = CHECK_HTTP.send(body ? b.GET().build() : b.method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
                HttpResponse<byte[]> first = r;
                while (first.previousResponse().isPresent()) first = first.previousResponse().get();
                got = new Asked(r.statusCode(), first.headers(), r.headers(), r.body(), "");
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); return new Asked(0, null, null, null, "interrupted"); }
            catch (IOException | RuntimeException e) { got = new Asked(0, null, null, null, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage())); }
            if (got.status() != 429) break;
        }
        return got;
    }

    /**
     * `model check`, the release's gate on the pins: for every pinned file ({@link #pinnedFiles}), is the file at its address the one
     * pinned? On Hugging Face the address names a revision, and Hugging Face's own sha256 and size for the file there (its
     * x-linked-etag and x-linked-size) are compared with the pin; a small file that Hugging Face keeps without a sha256 is fetched and
     * hashed. A file elsewhere (GitHub, at a commit) is compared by its size, and each pinned build of llama-swap and llama.cpp by the
     * sha256 GitHub's listing of its release gives. A pin that does not resolve or does not match fails the check. A file on Hugging
     * Face whose main has moved on is said in a line and does not fail it: that is how a newer upload is learned of, and a pin moves
     * only after the new file is measured. A host that answers 429 three times is said and does not fail it either.
     */
    public static int check(PrintStream out) {
        int bad = 0, changed = 0, limited = 0, moved = 0;
        for (Pinned p : pinnedFiles()) {
            Asked at = ask(p.url(), false);
            if (at.status() == 429) { limited++; out.println("  WAIT 429  " + p.url() + "  (the host is rate-limiting this machine; not checked, not proof of absence)"); continue; }
            if (at.status() != 200) { bad++; out.println("  GONE " + at.said() + "  " + p.url() + "  (" + p.what() + ")"); continue; }
            long size; String sha;
            if (p.mainUrl() == null) { size = at.last().firstValueAsLong("content-length").orElse(-1); sha = ""; }   // GitHub at a commit: by its size
            else {
                size = parseLong(at.linked("size"));
                sha = at.linked("etag");
                if (!sha.matches("[0-9a-f]{64}")) {   // a small file kept in git itself: its etag is git's own hash, so it is fetched and hashed
                    Asked whole = ask(p.url(), true);
                    if (whole.status() != 200 || whole.body() == null) { bad++; out.println("  GONE " + whole.said() + "  " + p.url() + "  (" + p.what() + ")"); continue; }
                    sha = sha256(whole.body()); size = whole.body().length;
                }
            }
            if (size == p.bytes() && (sha.isEmpty() || sha.equalsIgnoreCase(p.sha256()))) out.println("  ok   200  " + p.url());
            else {
                changed++;
                out.println("  DIFF 200  " + p.url() + "  (" + p.what() + ": " + (sha.isEmpty() ? "" : "sha256 " + sha + ", ") + (size < 0 ? "no size" : size + " bytes") + " there; the pin is "
                        + (sha.isEmpty() ? "" : "sha256 " + p.sha256() + ", ") + p.bytes() + " bytes)");
            }
            if (p.mainUrl() != null) {
                Asked main = ask(p.mainUrl(), false);
                String there = at.linked("etag"), now = main.linked("etag");
                String file = p.url().substring(p.url().lastIndexOf('/') + 1), rev = p.url().substring(p.url().indexOf("/resolve/") + 9, p.url().indexOf("/resolve/") + 21);
                if (main.status() == 200 && !now.isEmpty() && !now.equalsIgnoreCase(there)) {
                    moved++;
                    out.println("  note " + file + " (" + p.what() + ") on main is now " + (now.matches("[0-9a-f]{64}") ? "sha256 " + now : "another file") + ", " + main.linked("size") + " bytes; the pin stays at "
                            + rev + ": a newer file is measured before a pin moves to it");
                } else if (main.status() == 404) { moved++; out.println("  note " + file + " (" + p.what() + ") is no longer on main; the pin at " + rev + " still serves it"); }
            }
        }
        for (Build b : pinnedBuilds()) {
            Asked listing = ask(b.listing(), true);
            Map<String, String> digests = new HashMap<>();
            if (listing.status() == 200) {
                try { for (JsonNode a : JSON.readTree(listing.body()).path("assets")) digests.put(a.path("name").asText(), a.path("digest").asText("").replaceFirst("^sha256:", "")); }
                catch (IOException e) { listing = new Asked(0, null, null, null, "the listing is not JSON"); }
            }
            for (String asset : b.assets()) {
                String u = b.downloads() + asset;
                if (listing.status() == 200) {
                    String d = digests.get(asset);
                    if (d == null) { bad++; out.println("  GONE 404  " + u + "  (not in the release's listing)"); }
                    else if (d.isEmpty() || d.equalsIgnoreCase(sums.get(asset))) out.println("  ok   200  " + u);
                    else { changed++; out.println("  DIFF 200  " + u + "  (GitHub gives sha256 " + d + "; the pin is " + sums.get(asset) + ")"); }
                    continue;
                }
                Asked at = ask(u, false);   // the listing did not answer: the asset by its address alone
                if (at.status() == 429) { limited++; out.println("  WAIT 429  " + u + "  (the host is rate-limiting this machine; not checked, not proof of absence)"); }
                else if (at.status() == 200) out.println("  ok   200  " + u + "  (by its address: the release's listing answered " + listing.said() + ")");
                else { bad++; out.println("  GONE " + at.said() + "  " + u); }
            }
        }
        if (bad == 0 && changed == 0 && limited == 0) out.println("  every pinned file is the one pinned, at its revision, and every pinned build resolves");
        if (bad > 0) out.println("  " + bad + " missing: re-point the pin (its revision, sha256 and size) before a release");
        if (changed > 0) out.println("  " + changed + " not the file pinned: the file at the pin's address is not the one the pin records; find out why before a release");
        if (moved > 0) out.println("  " + moved + " moved on main (said above): the pins still serve the files they name; not a failure");
        if (limited > 0) out.println("  " + limited + " not checked: the host answered 429 (rate-limited) three times; nothing is known to be missing, run the check again later");
        return bad == 0 && changed == 0 ? 0 : 1;
    }

    static long parseLong(String s) { try { return Long.parseLong(s.strip()); } catch (NumberFormatException e) { return -1; } }

    static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** The pause between attempts when a host answers 429; a test sets it to 0. */
    static long checkBackoffMs = 20_000;

    /** The other product's settings file, when it is not this product's own; its drive line, or null. */
    static String siblingDrive() {
        Path own = Config.userConfigPath().toAbsolutePath();
        Path sib = Path.of(home(), ".codezaiku", "config").toAbsolutePath();
        if (sib.equals(own) || !Files.isRegularFile(sib)) return null;
        try {
            for (String line : Files.readAllLines(sib, StandardCharsets.UTF_8)) {
                String t = line.strip();
                if (t.startsWith("drive") && t.contains("=")) return t.substring(t.indexOf('=') + 1).strip();
            }
        } catch (IOException ignored) { }
        return null;
    }

    static String stem(String name) { int i = name.lastIndexOf('.'); return (i > 0 ? name.substring(0, i) : name).toLowerCase(Locale.ROOT); }

    /**
     * After an update, or when the machine changed: the model this release suggests for this machine against the one installed. One line
     * when they differ and the installed one was our suggestion; "" when they agree, when nothing of ours is installed, or when the person
     * chose the model themselves. Nothing is switched for anybody: a switch is a download of many gigabytes and different answers.
     */
    public static String suggestionNotice() {
        try {
            Path dir = dir();
            if (!Files.exists(dir.resolve("plan.properties"))) return "";
            Map<String, String> m = readPlan(dir);
            String have = m.getOrDefault("name", "");
            boolean ours = ROWS.stream().anyMatch(r -> r.name().equals(have));
            if (!m.getOrDefault("chosen", ours ? "suggested" : "yours").equals("suggested")) return "";
            if (unsupported() != null) return "";
            Fit fit = suggested(null, m.getOrDefault("gpus", "all"));
            Row now = fit == null ? null : fit.row();
            if (now == null || now.name().equals(have)) return "";
            return "This version suggests " + now.name() + " for this machine" + (now.moe() != null ? " (its experts run from RAM, so a small card is enough)" : "") + "; it runs " + have
                    + ". To change: researchzosho model switch   (a download" + sizeNote(now) + "; the old file stays until `researchzosho model prune`)";
        } catch (Exception e) { return ""; }
    }

    /** Replace the installed model: the suggested one, or the one named. The card, the idle minutes and the sharing stay as they were. */
    public static String switchTo(String name, PrintStream out) {
        try {
            Path dir = dir();
            if (!Files.exists(dir.resolve("plan.properties"))) return "!no model of ours is installed here; `researchzosho model install`";
            if (setUpByAnother(dir)) return "!the model server here is another program's, and this program does not change its model";   // a switch is an uninstall and an install: neither is this program's to do there
            Map<String, String> m = readPlan(dir);
            String gpus = m.getOrDefault("gpus", "all");   // the card stays as it was, and it is the one the new model is sized by
            Row to = null;
            if (name == null || name.isBlank()) {
                if (unsupported() != null) return "!" + unsupported();
                Fit f = suggested(null, gpus);
                if (f == null) return "!" + noneFitsSaid(null, gpus);
                to = baseRow(f.row().name());
            }
            else for (Row r : ROWS) if (r.name().equalsIgnoreCase(name.strip())) to = r;
            if (to == null) return "!no model called " + name + "; the measured ones: " + String.join(", ", ROWS.stream().map(Row::name).toList());
            if (to.name().equals(m.get("name"))) return "!" + to.name() + " is the model already installed";
            if (suggested(to, gpus) == null) return "!" + noneFitsSaid(to, gpus);   // before anything is downloaded or taken away
            int idle = Integer.parseInt(m.getOrDefault("idle_minutes", String.valueOf(DEFAULT_IDLE_MINUTES))); boolean share = Boolean.parseBoolean(m.getOrDefault("share", "false"));
            // the download first: a failed one leaves the running model as it was
            Files.createDirectories(modelsDir());
            Path file = modelsDir().resolve(to.file());
            String inTheWay = notThePinned(file);
            if (inTheWay != null) return "!" + inTheWay;
            if (!Files.isRegularFile(file)) { out.println("  Downloading " + to.file() + sizeNote(to) + " into " + modelsDir() + "."); fetchChecked(to.url(), file, out); }
            String gone = uninstall(true);
            if (gone.startsWith("!")) return gone;
            return install(null, name == null || name.isBlank() ? null : to, gpus, idle, share, out);
        } catch (Exception e) { return "!" + e.getMessage(); }
    }

    /** The model files in the models folder that the installed model does not use, with their sizes; deleted when {@code delete}. */
    public static String prune(boolean delete, PrintStream out) {
        try {
            Path dir = dir();
            Set<String> keep = new HashSet<>(List.of(EMBED_FILE, GUARD_FILE));
            if (Files.exists(dir.resolve("plan.properties"))) {
                Map<String, String> m = readPlan(dir);
                Path f = Path.of(m.getOrDefault("file", ""));
                if (f.getFileName() != null) keep.add(f.getFileName().toString());
                keep.add("mmproj-" + m.getOrDefault("name", "") + "-F16.gguf");
            }
            if (!Files.isDirectory(modelsDir())) return "nothing to remove";
            long total = 0; int n = 0;
            try (var ls = Files.list(modelsDir())) {
                for (Path f : ls.filter(x -> x.getFileName().toString().endsWith(".gguf") || x.getFileName().toString().endsWith(".part")).sorted().toList()) {
                    if (keep.contains(f.getFileName().toString())) continue;
                    long size = Files.size(f); total += size; n++;
                    out.println("  " + f.getFileName() + "  " + String.format(Locale.ROOT, "%.1f GB", size / 1e9) + (delete ? "  removed" : ""));
                    if (delete) Files.delete(f);
                }
            }
            if (n == 0) return "nothing to remove: every model file in " + modelsDir() + " is in use";
            return String.format(Locale.ROOT, "%d file(s), %.1f GB", n, total / 1e9) + (delete ? " removed" : " not used by the installed model. Remove them: researchzosho model prune --yes");
        } catch (Exception e) { return "!" + e.getMessage(); }
    }

    /** Whether the service is registered, per platform. */
    /** The container a start script of this folder starts ({@code docker run … --name <it>}); {@code otherwise} when the script is not there or names none. */
    static String containerOf(Path script, String otherwise) {
        try {
            if (Files.isRegularFile(script)) {
                Matcher m = Pattern.compile("--name\\s+([A-Za-z0-9][A-Za-z0-9_.-]*)").matcher(Files.readString(script, StandardCharsets.UTF_8));
                if (m.find()) return m.group(1);
            }
        } catch (IOException ignored) { }
        return otherwise;
    }

    /**
     * The config with every stop command naming the container that its own start script starts. The two can disagree where this folder
     * is one that two programs' installers write (a home they share): one wrote the start script under its container's name, the other
     * rewrote the config with its own. The proxy then stopped a container that was never there, so a model that went idle, or was
     * unloaded, stayed up and kept its memory.
     */
    static String stopsWhatStarts(String yaml) {
        Matcher m = Pattern.compile("(?m)^(\\s*cmd:\\s*(\\S+\\.sh)\\b[^\\n]*\\n\\s*cmdStop:\\s*docker stop\\s+)(\\S+)").matcher(yaml);
        StringBuilder out = new StringBuilder();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + containerOf(Path.of(m.group(2)), m.group(3))));
        m.appendTail(out);
        return out.toString();
    }

    /**
     * The systemd unit that runs this folder's proxy: this program's own, or the one another program's installer made for the same folder.
     * A restart sent to a unit that is not there does nothing and says nothing, and the proxy rereads its config only on a restart.
     */
    static String proxyUnit() {
        Path own = unitPath(Os.linux);
        if (Files.isRegularFile(own) || own.getParent() == null || !Files.isDirectory(own.getParent())) return UNIT;
        String swap = dir().resolve("llama-swap").toString();
        try (Stream<Path> units = Files.list(own.getParent())) {
            for (Path u : units.filter(x -> x.getFileName().toString().endsWith(".service")).sorted().toList())
                if (Files.readString(u, StandardCharsets.UTF_8).contains(swap)) return u.getFileName().toString().replaceFirst("\\.service$", "");
        } catch (IOException | RuntimeException ignored) { }
        return UNIT;
    }

    /**
     * Puts right an install saved with a stop command that names a container its start script does not start (see {@link #stopsWhatStarts}):
     * the command is corrected, the proxy is restarted to read it, and a model the old command left running is stopped, so the next
     * request starts it afresh under its name. What it did, in a sentence; "" when there was nothing to put right; "!" and why when it could not.
     */
    public static String repairStop() {
        if (os != Os.linux) return "";
        try {
            Path cfg = dir().resolve("config.yaml");
            if (!Files.isRegularFile(cfg)) return "";
            String y = Files.readString(cfg, StandardCharsets.UTF_8), right = stopsWhatStarts(y);
            if (right.equals(y)) return "";
            Files.writeString(cfg, right, StandardCharsets.UTF_8);
            runner.run(List.of("systemctl", "--user", "restart", proxyUnit()));
            String left = containerOf(dir().resolve("run.sh"), null);
            if (left != null) runner.run(List.of("docker", "stop", left));
            return "the model server's stop command named a container that its start script does not start, so a model that went idle was never stopped and kept its memory. The command is corrected and the proxy restarted; the model starts again on the next request";
        } catch (Exception e) { return "!" + e.getMessage(); }
    }

    static String serviceState() {
        try {
            return switch (os) {
                case linux -> runner.run(List.of("systemctl", "--user", "is-active", proxyUnit())).out().strip();
                case macos -> runner.run(List.of("launchctl", "print", "gui/" + uid() + "/" + LABEL)).code() == 0 ? "loaded" : "not loaded";
                case windows -> runner.run(List.of("schtasks", "/query", "/tn", TASK)).code() == 0 ? "task registered" : "no task";
            };
        } catch (Exception e) { return "unknown"; }
    }

    /** A few lines for `model status`. */
    /** What a later release needs to rewrite the config: the row, the file, the card, the idle minutes, the listen address. */
    static String planProperties(Row row, Path modelFile, String gpus, int idleMinutes, boolean share) {
        return "# ResearchZosho: what `model install` was told; a later release rewrites config.yaml from this\n"
                + "name=" + row.name() + "\nfile=" + modelFile.toAbsolutePath() + "\nctx=" + row.ctx() + "\nparallel=" + row.parallel() + "\nextra=" + row.extra().replace("\n", " ")
                + "\ngpus=" + gpus + "\nidle_minutes=" + idleMinutes + "\nshare=" + share + "\n";
    }

    /**
     * The plan's lines that say its setting was chosen for the card by the measured sizes ({@code setting=card}; an install without it runs
     * the one setting of an earlier release), and where its experts and its picture reader go when not everything is on the card.
     */
    static String sizeLines(String placement) { return sizeLines(placement, false); }

    /** The same, and {@code embed=no-room} when the embeddings server gave way to the model on this card: no later upgrade adds it. */
    static String sizeLines(String placement, boolean embedGaveWay) {
        return "setting=card\n" + (placement == null || placement.isEmpty() ? "" : "placement=" + placement + "\n") + (embedGaveWay ? "embed=no-room\n" : "");
    }

    /** The same lines read back from a plan, to write them again when the rest of the plan is rewritten. */
    static String sizeProperties(Map<String, String> m) {
        return !"card".equals(m.get("setting")) ? "" : sizeLines(m.get("placement"), "no-room".equals(m.get("embed")));
    }

    /** The flags an install chose for where its experts and picture reader go ({@link Fit#placement}); null for an install that chose none (an earlier release's). */
    static String placementOf(Map<String, String> m) { return "card".equals(m.get("setting")) ? m.getOrDefault("placement", "") : null; }

    /**
     * The model an install runs, as it runs it: its row ({@link #ROWS}, by its file) at the install's own setting (its plan's ctx, parallel
     * and flags); for a model of the person's own, a row made from the plan. Every reading of an installed model's setting goes through it.
     */
    static Row installedRow(Map<String, String> m) {
        Path modelFile = Path.of(m.getOrDefault("file", ""));
        String file = modelFile.getFileName() == null ? "" : modelFile.getFileName().toString();
        Row known = null;
        for (Row r : ROWS) if (r.file().equals(file)) known = r;
        int ctx = parseInt(m.get("ctx"), known != null ? known.ctx() : 16384), parallel = parseInt(m.get("parallel"), known != null ? known.parallel() : 1);
        String extra = m.containsKey("extra") ? m.get("extra") : known != null ? known.extra() : "";
        if (known != null) return new Row(known.name(), known.minGb(), known.hf(), known.revision(), known.file(), known.sha256(), known.bytes(), ctx, parallel, extra, known.moe());
        return new Row(m.getOrDefault("name", stem(file)), 0, "", file, "", ctx, parallel, extra);
    }

    static int parseInt(String s, int otherwise) { try { return s == null ? otherwise : Integer.parseInt(s.strip()); } catch (NumberFormatException e) { return otherwise; } }

    /** The card an install in {@code dir} is on, as its plan says (`--gpu` as it was given): "all" when it names none, or nothing can be read. */
    static String planGpus(Path dir) {
        try { return readPlan(dir).getOrDefault("gpus", "all"); } catch (IOException | RuntimeException e) { return "all"; }
    }

    /** An install of ours that predates the embeddings server: read its plan back, or reconstruct it from the files it wrote. */
    static Map<String, String> readPlan(Path dir) throws IOException {
        Map<String, String> m = new HashMap<>();
        Path props = dir.resolve("plan.properties");
        if (Files.exists(props)) {
            for (String line : Files.readAllLines(props, StandardCharsets.UTF_8)) { int eq = line.indexOf('='); if (eq > 0 && !line.startsWith("#")) m.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip()); }
            return m;
        }
        String y = Files.readString(dir.resolve("config.yaml"), StandardCharsets.UTF_8);
        Matcher n = Pattern.compile("\"([^\"]+)\":\\s*\\n\\s*cmd:").matcher(y);
        if (!n.find()) return m;
        m.put("name", n.group(1));
        Matcher t = Pattern.compile("ttl:\\s*(\\d+)").matcher(y);
        m.put("idle_minutes", t.find() ? String.valueOf(Integer.parseInt(t.group(1)) / 60) : String.valueOf(DEFAULT_IDLE_MINUTES));
        String server = y;   // where -m, -c, --parallel and --gpus live: run.sh on Linux, the cmd line elsewhere
        Path run = dir.resolve("run.sh");
        if (Files.exists(run)) server = Files.readString(run, StandardCharsets.UTF_8);
        Matcher f = Pattern.compile("-m\\s+(\\S+)").matcher(server);
        if (f.find()) { String file = f.group(1); m.put("file", file.startsWith("/m/") ? modelsDir().resolve(file.substring(3)).toString() : file); }
        Matcher c = Pattern.compile("-c\\s+(\\d+)").matcher(server); if (c.find()) m.put("ctx", c.group(1));
        Matcher pl = Pattern.compile("--parallel\\s+(\\d+)").matcher(server); if (pl.find()) m.put("parallel", pl.group(1));
        Matcher g = Pattern.compile("--gpus\\s+(?:'\"device=([^\"]+)\"'|(all))|VISIBLE_DEVICES=(\\S+)").matcher(server);   // CUDA's --gpus, or the device variable the ROCm and Vulkan scripts set
        m.put("gpus", g.find() ? (g.group(1) != null ? g.group(1) : g.group(3) != null ? g.group(3) : "all") : "all");
        Matcher x = Pattern.compile("--chat-template-kwargs\\s+(\\S+)").matcher(server); m.put("extra", x.find() ? "--chat-template-kwargs " + x.group(1) : "");
        boolean share = false;
        try { share = Files.readString(unitPath(os), StandardCharsets.UTF_8).contains("0.0.0.0:" + PORT); } catch (IOException ignored) { }
        m.put("share", String.valueOf(share));
        return m;
    }

    /**
     * Bring an install of ours up to this release, rule by rule, each on its own: the slot of an earlier release, the idle times, the
     * embeddings server beside the model, and the guard model beside it ({@link #guardRule}). Returns "" when there is nothing to do (no
     * install here, or already current), the model's name when the config was rewritten and the service restarted, or "!reason" when a
     * rule could not be carried out (the others are). Runs at every daemon start, so `update now` carries it out without a word from the
     * person; on a machine that serves only the model, `update now` runs it ({@code model upgrade}). The guard's proof is made in the
     * background there.
     */
    public static String upgrade(PrintStream out) { return upgrade(out, false, false); }

    /**
     * The same; {@code wait}: the guard's proof is made before this returns (a command the person waits on), else in the background;
     * {@code again}: a guard that had no room, or was taken out again, is tried once more ({@code model install} given again).
     * Two processes of this machine (the service's start and a command) take their turn: the rules are run under a lock in the folder.
     */
    static String upgrade(PrintStream out, boolean wait, boolean again) {
        Path dir = dir();
        if (!Files.exists(dir.resolve("config.yaml"))) return "";
        try (FileChannel ch = FileChannel.open(dir.resolve("upgrade.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock held = ch.lock()) {
            String chat = chatRules(out), guard;
            try { guard = guardRule(out, wait, again); } catch (Exception e) { guard = "!" + e.getMessage(); }
            if (chat.startsWith("!")) return chat;
            return !chat.isEmpty() ? chat : guard;
        } catch (IOException e) { return "!" + e.getMessage(); }
    }

    /** The rules for the model itself and the embeddings server beside it ({@link #upgrade}); "" for a guard alone ({@code model install --guard}). */
    static String chatRules(PrintStream out) {
        try {
            Path dir = dir();
            Path cfg = dir.resolve("config.yaml");
            if (!Files.exists(cfg)) return "";
            if ("true".equals(readPlan(dir).get("guard_only"))) return "";   // no model of its own: its guard is the guard rule's
            String resized = resizeRule(dir, out);   // an install of an earlier release whose model never answered, set up for more than its card holds
            if (!resized.isEmpty()) return resized;
            String y = Files.readString(cfg, StandardCharsets.UTF_8);
            boolean slot = slotRule(dir, out);   // the slot of an earlier release, in the start script and the config
            boolean cores = coresRule(dir, out);   // the cores an earlier release chose for the model's experts, in the start script
            if (slot) y = Files.readString(cfg, StandardCharsets.UTF_8);
            if (y.contains("\"" + EMBED_NAME + "\":")) {
                String idle = idleRule(dir, cfg, y, out);
                if ((slot || cores) && idle.isEmpty()) { restartProxy(dir, unitPath(os), out); return readPlan(dir).getOrDefault("name", ""); }   // the proxy starts the model with its new slot, or on its new cores
                return idle;
            }
            String embedTag = embedTagFor(os);
            if (embedTag == null) return cores ? onNewCores(dir, out) : "";   // nothing to add on this machine
            Map<String, String> m = readPlan(dir);
            if ("no-room".equals(m.get("embed"))) return cores ? onNewCores(dir, out) : "";   // it gave way to the model on this card when it was set up: it would not fit beside it
            if (!m.containsKey("name") || !m.containsKey("file")) return "!the model config in " + dir + " could not be read back; `researchzosho model uninstall` and `model install` again";
            Path modelFile = Path.of(m.get("file"));
            Row known = null; for (Row r : ROWS) if (r.file().equals(modelFile.getFileName().toString())) known = r;
            Row row = installedRow(m);   // the model at the install's own setting: a config written again here keeps it
            String gpus = m.getOrDefault("gpus", "all"); int idle = chatIdle(m); boolean share = Boolean.parseBoolean(m.getOrDefault("share", "false"));
            if ("llama".equals(embedTag)) {
                Path ef = modelFile.getParent().resolve(EMBED_FILE);
                String efInTheWay = notThePinned(ef);
                if (efInTheWay != null) return "!" + efInTheWay;
                if (!Files.isRegularFile(ef)) { out.println("  Downloading " + EMBED_FILE + " (about 0.6 GB) into " + modelFile.getParent() + "."); fetchChecked(EMBED_URL, ef, out); }
            }
            // the install stays set up the way it is (0.8.1): with no way out the embeddings server needs its model's folder, since it cannot fetch
            Shut shut = os == Os.linux ? shutOf(m) : null;
            // beside another program's model server (CodeZaiku's, in a home the two share) this program adds its embeddings server and changes
            // nothing of that program's: its lines in the config, its start script, its plan lines, its network. When its model has no way out
            // the embeddings server gets none either, on a network of this program's own, made on a range of this program's own (the other
            // program's network and range are its own, and its uninstall or a change of its way removes them); when none can be made the
            // embeddings server is not added, and that is said
            boolean beside = os == Os.linux && anotherPrograms(dir);
            if (beside) {
                if (Pattern.compile("(?m)^groups:").matcher(y).find()) return "";   // a config with groups of its own is not of the shape this program adds to
                shut = null;
                if (noWayOutNetwork(Files.readString(dir.resolve("run.sh"), StandardCharsets.UTF_8)) != null) {
                    Made made = makeNetwork();
                    if (made.shut() == null) return "!" + Chrome.now().t("the embeddings server was not added beside the model server another program set up with no way out to the network, because {0}; search by meaning stays off, and the next start of the service tries again", made.why());
                    shut = made.shut();
                }
            }
            String folder = null;
            if (os == Os.linux && !"llama".equals(embedTag)) {
                Files.createDirectories(Embed.dir());
                folder = Embed.modelFolder();
                if (folder == null && shut != null) {
                    try { folder = Embed.fetchModel(); }
                    catch (Exception e) { return "!" + Chrome.now().t("the embeddings model could not be fetched ({0}); search by meaning stays off, and the next start of the service tries again", String.valueOf(e.getMessage())); }
                }
            }
            Plan p = plan(os, row, modelFile, dir, unitPath(os), gpus, idle, share, embedTag, os == Os.linux ? gpu().build() : "", shut, folder, false, placementOf(m));
            int entry = p.configYaml().indexOf("  \"" + EMBED_NAME + "\":");
            if (beside && (entry < 0 || p.embedScript() == null)) return "";
            if (!beside) Files.writeString(dir.resolve("plan.properties"), planProperties(row, modelFile, gpus, idle, share) + "chosen=" + m.getOrDefault("chosen", known != null ? "suggested" : "yours") + "\n" + idleChosen(idle) + sizeProperties(m) + netProperties(m), StandardCharsets.UTF_8);
            if (p.embedScript() != null) { Files.createDirectories(Embed.dir()); Files.writeString(dir.resolve("run-embed.sh"), p.embedScript(), StandardCharsets.UTF_8); dir.resolve("run-embed.sh").toFile().setExecutable(true); }
            // the model's start script stays as it is, whoever wrote it, so the config's stop command names the container that script starts;
            // beside another program's model only this program's entry and its group are added after that program's lines
            Files.writeString(cfg, beside ? y + (y.endsWith("\n") ? "" : "\n") + p.configYaml().substring(entry) : stopsWhatStarts(p.configYaml()), StandardCharsets.UTF_8);
            restartProxy(dir, p.unit(), out);   // the proxy rereads its config only on a restart
            String beforeEmbed = Config.stored("RESEARCHZOSHO_EMBED");
            Path prev = dir.resolve("previous");
            if (Files.exists(prev)) { String[] lines = Files.readString(prev, StandardCharsets.UTF_8).split("\n", -1); if (lines.length < 3 || lines[2].isBlank()) Files.writeString(prev, (lines.length > 0 ? lines[0] : "") + "\n" + (lines.length > 1 ? lines[1] : "") + "\n" + (beforeEmbed == null ? "" : beforeEmbed) + "\n", StandardCharsets.UTF_8); }
            Config.set("RESEARCHZOSHO_EMBED", URL);
            out.println("  The model server of this machine now carries the embeddings server (" + Embed.MODEL + ") beside the model at " + URL + "; search by meaning is on. `researchzosho rebuild` indexes what is already on the shelves with it.");
            return row.name();
        } catch (Exception e) { return "!" + e.getMessage(); }
    }

    // ---- the guard model beside the model (2026-12-03) ----

    /**
     * The guard model added to an install of ours that has none: its file fetched and checked, its entry and its group put into the config
     * and nothing else changed, its start script written (Linux), the proxy restarted to read it; then proven ({@link #proveGuard}): it
     * answers in its own form, the model answers with it beside it, and the proxy has both loaded at once. Else it is taken out again
     * ({@link #takeGuardOut}). Not added when page_guard_drive is off, when the card has no room beside the model ({@link #guardOn}), or
     * when it was taken out or had no room before, unless {@code again}; each is said once and written in the plan. Beside another
     * program's model server it is added as the embeddings server is, with this program's own network when that server has no way out.
     * "" when nothing was added (said in a line when there was a reason); the model's name when the guard was added; "!" and why when
     * the config could not be read back.
     */
    static String guardRule(PrintStream out, boolean wait, boolean again) throws Exception {
        Path dir = dir(), cfg = dir.resolve("config.yaml");
        if (!Files.exists(cfg)) return "";
        String y = Files.readString(cfg, StandardCharsets.UTF_8);
        if (hasGuard(y) || PageGuard.off()) return "";
        // another program's model server (CodeZaiku's, in a home the two share) is left as it is: the library uses a guard there when that
        // program lists one, and puts none of its own into that program's config
        if (os == Os.linux && anotherPrograms(dir) || setUpByAnother(dir)) return "";
        Map<String, String> m = readPlan(dir);
        String decided = guardState(dir).getOrDefault("guard", "");
        if (!again && (decided.equals("no-room") || decided.equals("taken-out"))) return "";   // said when it was decided; `model install` tries again
        boolean only = "true".equals(m.get("guard_only"));
        Path models;
        String chat = null;
        Row row = null;
        if (only) models = modelsDir();
        else {
            if (!m.containsKey("name") || !m.containsKey("file")) return "";   // a config this program cannot read back is left as it is
            Path modelFile = Path.of(m.get("file"));
            models = modelFile.toAbsolutePath().getParent();
            chat = m.get("name");
            row = installedRow(m);   // the model at the install's own setting, its picture reader where the install put it
            if (guardOn(row, !m.getOrDefault("placement", "").contains("--no-mmproj-offload"), m.getOrDefault("gpus", "all")) == null) {
                recordGuard(dir, "no-room", "");
                out.println("  " + noRoomSaid());
                return "";
            }
        }
        String fetched = fetchGuard(models, out);
        if (!fetched.isEmpty()) { out.println("  " + fetched); return ""; }
        Shut shut = os == Os.linux ? shutOf(m) : null;
        String gpus = m.getOrDefault("gpus", "all"), build = os == Os.linux ? gpu().build() : "";
        Plan p = only ? guardOnlyPlan(os, dir, unitPath(os), gpus, build, shut)
                : plan(os, row, Path.of(m.get("file")), dir, unitPath(os), gpus, chatIdle(m), Boolean.parseBoolean(m.getOrDefault("share", "false")), null, build, shut, null, true, placementOf(m));
        String made = p.configYaml();
        int at = made.indexOf("  \"" + GUARD_NAME + "\":\n"), g = made.indexOf("  \"" + GUARD_GROUP + "\":\n");
        if (at < 0 || g < 0) return "";
        String entry = made.substring(at, blockEnd(made, at + 4 + GUARD_NAME.length())), group = made.substring(g, blockEnd(made, g + 4 + GUARD_GROUP.length()));
        if (p.guardScript() != null) { Files.writeString(dir.resolve("run-guard.sh"), p.guardScript(), StandardCharsets.UTF_8); dir.resolve("run-guard.sh").toFile().setExecutable(true); }
        Files.writeString(cfg, withGuardAdded(y, entry, group), StandardCharsets.UTF_8);
        recordGuard(dir, "added", "");
        restartProxy(dir, unitPath(os), out);   // the proxy rereads its config only on a restart
        GuardFound.forget();
        out.println("  " + addedSaid(chat == null));
        String model = chat;
        if (wait) settleGuard(dir, model, out);
        else { Thread t = new Thread(() -> settleGuard(dir, model, out), "guard-proof"); t.setDaemon(true); t.start(); }
        return chat == null ? GUARD_NAME : chat;
    }

    /** What install and upgrade say when the guard has no room: what it is for, its size, that the model goes on alone. */
    static String noRoomSaid() {
        return "There is no room on the card beside the model for the guard model (it needs about " + String.format(Locale.ROOT, "%.1f", GUARD_GB) + " GB), so it is not added. "
                + "Without it the model checks each page a research run fetches alone, as before.";
    }

    /** What install and upgrade say when the guard was added: what it is, its size, what it does, where it sits. */
    static String addedSaid(boolean alone) {
        return (alone ? "A guard model now runs on this machine's card at " + URL : "A guard model now sits beside the model on the same card, at " + URL)
                + " (Qwen3Guard, about 0.8 GB to download and " + String.format(Locale.ROOT, "%.1f", GUARD_GB) + " GB of the card). It reads each page a research run fetches first; "
                + "when it says the page is safe, the model is not asked two of its three questions about the page, which saves time. The question about sexual content "
                + "involving a child is always asked of the model. The library finds the guard by itself; researchzosho settings set page_guard_drive off turns it off.";
    }

    /** The guard's file in {@code models}, fetched and checked when it is not there: "" when it is there, else the line that says why it is not. */
    static String fetchGuard(Path models, PrintStream out) throws IOException {
        Path gf = models.resolve(GUARD_FILE);
        String inTheWay = notThePinned(gf);
        if (inTheWay != null) return "The guard model was not added: " + inTheWay;
        if (Files.isRegularFile(gf)) return "";
        Files.createDirectories(models);
        out.println("  Downloading the guard model " + GUARD_FILE + " (about 0.8 GB) into " + models + ". It is checked when it is done.");
        try { fetchChecked(GUARD_URL, gf, out); return ""; }
        catch (Exception e) { return "The guard model could not be downloaded (" + e.getMessage() + "). The model checks each page alone, as before; the next start of the service, or researchzosho model install, tries again."; }
    }

    /** The proof of a guard just added, and the step back when it does not hold: written in the plan, and said. */
    static void settleGuard(Path dir, String chat, PrintStream out) {
        try {
            String why = proveGuard(chat);
            if (why.isEmpty()) { recordGuard(dir, "proven", ""); out.println("  Tried just now: the guard model answered as it should" + (chat == null ? "." : ", and the model answered with the guard loaded beside it.")); }
            else takeGuardOut(dir, why, out);
        } catch (Exception e) { out.println("  The guard model could not be tried (" + e.getMessage() + "). It stays; when it does not answer, the page check asks the model as before."); }
    }

    /**
     * Whether a guard just added holds: it answers a page's words in its own two-line form (which also shows that the server renders
     * its chat template); then the model ({@code chat}, none for a guard alone) answers with it beside it, nothing let go before; and the
     * proxy lists both as loaded at once, so neither swapped the other out. "" when it holds, else why not.
     */
    static String proveGuard(String chat) throws Exception {
        if (runner != REAL_RUNNER && asker == REAL_ASKER) throw new IllegalStateException("a test that stands in for the machine has to stand in for the model's answers too (ModelServer.asker)");
        Chrome c = Chrome.now();
        if (!answersWithin(30)) return c.t("the proxy did not answer at {0}", URL);
        String g = asker.guard(URL, PROOF_SECONDS);
        if (g.startsWith("!")) return "the guard model did not answer as it should (" + g.substring(1) + ")";
        if (chat == null) return "";
        String a = asker.complete(URL, chat, PROOF_SECONDS);
        if (a.startsWith("!")) return "with the guard model beside it, the model did not answer (" + a.substring(1) + ")";
        String running = loaded.apply(URL);
        if (!loadedNow(running, GUARD_NAME) || !loadedNow(running, chat)) return "the model and the guard model were not both loaded at once, so one would have pushed the other out of the card's memory";
        return "";
    }

    /** Whether llama-swap's /running names {@code model} as loaded (ready, or with no state said). */
    static boolean loadedNow(String running, String model) {
        try {
            for (JsonNode r : JSON.readTree(running == null || running.isBlank() ? "{}" : running).path("running"))
                if (model.equals(r.path("model").asText()) && r.path("state").asText("ready").equals("ready")) return true;
        } catch (IOException e) { return false; }
        return false;
    }

    /** The guard taken out again: its entry and group out of the config, its start script and container gone, the proxy restarted, the plan saying why. */
    static void takeGuardOut(Path dir, String why, PrintStream out) throws Exception {
        Path cfg = dir.resolve("config.yaml");
        if (Files.isRegularFile(cfg)) Files.writeString(cfg, withoutGuard(Files.readString(cfg, StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
        Files.deleteIfExists(dir.resolve("run-guard.sh"));
        if (os == Os.linux) runner.run(List.of("docker", "stop", GUARD_CONTAINER));
        recordGuard(dir, "taken-out", why);
        restartProxy(dir, unitPath(os), out);
        GuardFound.forget();
        out.println("  The guard model was taken out again, because " + why + ". The model checks each page alone, as before; researchzosho model install tries the guard again.");
    }

    /**
     * What became of the guard on this machine, in a file of its own ({@code guard.properties}, never the plan another program may have
     * written): added, proven, no-room or taken-out, the day, and why it was taken out.
     */
    static void recordGuard(Path dir, String state, String why) throws IOException {
        Files.writeString(dir.resolve(GUARD_STATE), "# ResearchZosho: what became of the guard model beside the model\nguard=" + state + "\n"
                + (why == null || why.isBlank() ? "" : "guard_reason=" + why.replace("\n", " ") + "\n") + "guard_tried=" + LocalDate.now() + "\n", StandardCharsets.UTF_8);
    }

    static final String GUARD_STATE = "guard.properties";

    /** The guard's state on this machine ({@link #recordGuard}); empty when nothing was recorded. */
    static Map<String, String> guardState(Path dir) {
        Map<String, String> m = new HashMap<>();
        try {
            Path f = dir.resolve(GUARD_STATE);
            if (Files.isRegularFile(f)) for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) { int eq = line.indexOf('='); if (eq > 0 && !line.startsWith("#")) m.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip()); }
        } catch (IOException ignored) { }
        return m;
    }

    /** The guard alone ({@code model install --guard} on a machine whose model is elsewhere): the proxy's config with the guard and nothing else. */
    static Plan guardOnlyPlan(Os os, Path dir, Path unit, String gpus, String build, Shut shut) {
        // the plan of a model with the guard beside it, of which only the guard is kept: the model's entry, made for a name no model has, is cut out
        Plan full = plan(os, new Row("no-model", 0, "", GUARD_FILE, "", GUARD_CTX, GUARD_PARALLEL, ""), modelsDir().resolve(GUARD_FILE), dir, unit, gpus, DEFAULT_IDLE_MINUTES, false, null, build, null, null, true);
        String y = full.configYaml();
        int first = y.indexOf("models:\n") + "models:\n".length(), guard = y.indexOf("  \"" + GUARD_NAME + "\":\n");
        String cfg = y.substring(0, first) + y.substring(guard);
        String gs = full.guardScript();
        if (shut != null && gs != null) {
            Map<String, String> turned = toShut(dir, Map.of("config.yaml", cfg, "run-guard.sh", gs), shut);
            if (turned != null) { cfg = turned.get("config.yaml"); gs = turned.get("run-guard.sh"); }
        }
        return new Plan(full.row(), full.modelFile(), dir, unit, cfg, null, full.unitText(), null, false, gs, true);
    }

    /** The proxy started again, so it reads its config: by the system's own way on Linux and macOS, by its number on Windows. */
    static void restartProxy(Path dir, Path unit, PrintStream out) throws Exception {
        switch (os) {
            case linux -> runner.run(List.of("systemctl", "--user", "restart", proxyUnit()));
            case macos -> { runner.run(List.of("launchctl", "bootout", "gui/" + uid() + "/" + LABEL)); runner.run(List.of("launchctl", "bootstrap", "gui/" + uid(), unit.toString())); }
            case windows -> { String left = stopOurProxy(dir); if (!left.isEmpty()) out.println("  " + left); detach.start(List.of("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", unit.toString())); }
        }
    }

    /**
     * An install of ours brought to this release's idle times (0.8.0 review, round C2): the chat model's ({@link #chatIdle}) and the
     * embeddings model's ({@link ModelsAwake#embedIdleMinutes}), written into its config's ttl lines and its plan, the proxy restarted.
     * "" when they are as they should be; else the model's name.
     */
    static String idleRule(Path dir, Path cfg, String y, PrintStream out) throws Exception {
        Map<String, String> m = readPlan(dir);
        Matcher first = Pattern.compile("(?m)^  \"([^\"]+)\":\\s*\\n\\s*cmd:").matcher(y);
        if (!first.find()) return "";
        String name = first.group(1);
        int chat = chatIdle(m), embed = ModelsAwake.embedIdleMinutes();
        // beside another program's model only this program's embeddings server is this program's to set: that program's model keeps its own idle time
        boolean beside = os == Os.linux && anotherPrograms(dir);
        String now = beside ? withTtl(y, EMBED_NAME, embed * 60) : withTtl(withTtl(y, name, chat * 60), EMBED_NAME, embed * 60);
        if (now.equals(y)) return "";
        Files.writeString(cfg, now, StandardCharsets.UTF_8);
        if (beside) {
            restartProxy(dir, unitPath(os), out);
            out.println("  The embeddings server beside the model now stops after " + (embed == 0 ? "no idle time (it stays loaded)" : embed + " idle minutes") + "; work that runs keeps it loaded.");
            return name;
        }
        Path props = dir.resolve("plan.properties");
        if (Files.exists(props)) {
            String pp = Files.readString(props, StandardCharsets.UTF_8).replaceAll("(?m)^idle_minutes=.*$", "idle_minutes=" + chat).replaceAll("(?m)^idle_chosen=.*\\n?", "");
            Files.writeString(props, pp + (pp.endsWith("\n") ? "" : "\n") + idleChosen(chat), StandardCharsets.UTF_8);
        }
        restartProxy(dir, unitPath(os), out);
        out.println("  The model server of this machine now lets the model go after " + chat + " idle minutes and the embeddings model after " + (embed == 0 ? "none (it stays loaded)" : embed + "") + "; work that runs keeps them loaded.");
        return name;
    }

    /**
     * Whether an install's plan says its model never answered and the measured sizes say it could not have: the install of an earlier
     * release (no {@code setting=card} line) of the program's own suggestion ({@code chosen=suggested}, or no {@code chosen} line and a row of
     * {@link #ROWS}), on Linux, whose plan holds the two lines the failure path of 0.8.1 to 0.8.5 left when the model gave no answer with no
     * way out ({@code network_why=unproven}, and {@code network_reason} in the words "the model did not answer through it (…)", in any of
     * the program's languages), and whose model at its setting holds more of the card than the card has in all ({@link #SIZES},
     * {@link #cardMiB}). Those two lines alone cannot tell it from a model that answered the earlier way (the old path wrote them either
     * way); a setting larger than the card can be neither. Null when not; else the row as the install runs it.
     */
    static Row neverAnswered(Path dir) {
        try {
            if (os != Os.linux || !Files.isRegularFile(dir.resolve("plan.properties")) || anotherPrograms(dir) || !Files.isRegularFile(unitPath(os))) return null;
            Map<String, String> m = readPlan(dir);
            if ("true".equals(m.get("guard_only")) || "card".equals(m.get("setting")) || !m.containsKey("file")) return null;
            Row row = installedRow(m);
            if (baseRow(row.name()) == null || !m.getOrDefault("chosen", "suggested").equals("suggested")) return null;
            if (!"unproven".equals(m.get("network_why")) || !silentModel(m.getOrDefault("network_reason", ""))) return null;
            // the machine is asked only now, of an install whose own plan says its model was silent: one that works, or another program's, is told from its files alone
            if (budgetIsRamShare()) return null;
            Held h = heldOf(row);
            double card = cardMiB(m.getOrDefault("gpus", "all"));
            if (h == null || card <= 0) return null;
            String run = Files.isRegularFile(dir.resolve("run.sh")) ? Files.readString(dir.resolve("run.sh"), StandardCharsets.UTF_8) : "";
            boolean picturesOnCard = VISION.containsKey(row.name()) && row.moe() == null && !run.contains("--no-mmproj-offload");
            int held = picturesOnCard ? h.withPicture() : h.withoutPicture();
            return held > card ? row : null;
        } catch (Exception e) { return null; }
    }

    /** Whether a plan's reason is the model's silence through the network with no way out, in the words of any of the program's languages. */
    static boolean silentModel(String reason) {
        List<String> codes = new ArrayList<>(List.of(Chrome.EN));
        codes.addAll(Chrome.FILES);
        for (String code : codes) {
            String form = Chrome.in(code).t("the model did not answer through it ({0})");
            if (!within(reason, form).equals(reason)) return true;
        }
        return false;
    }

    /**
     * An install whose model never answered because it was set up for more than its card holds ({@link #neverAnswered}) is chosen for again
     * at an upgrade: the same model at the largest setting the card holds now, its start script and its plan changed for it and nothing
     * else, the proxy started again to read them, and said in a line. When the model fits the card at no setting, nothing is changed and
     * the line says what `model install` sets up instead (another model: a download, which an upgrade does not make by itself). "" when
     * there is nothing to do; the model's name when it was set up again; "!" and why when its start script is not as this program wrote it.
     */
    static String resizeRule(Path dir, PrintStream out) throws Exception {
        Row row = neverAnswered(dir);
        if (row == null) return "";
        String gpus = planGpus(dir);   // the card it is on
        Fit fit = besideItsEmbed(baseRow(row.name()), gpus);   // the same model, beside the embeddings server as the install has it or will have it
        String before = staleSaid(row, gpus);
        if (fit == null) {
            Fit other = suggested(null, gpus);
            out.println("  " + before + (other == null ? " " + noneFitsSaid(null, gpus).replaceFirst("^no model", "No model")
                    : " It fits this card at no setting; researchzosho model install sets up " + other.row().name() + " instead, which fits" + (other.row().bytes() > 0 ? " (a download of about " + Math.round(other.row().bytes() / 1e9) + " GB)" : "") + "."));
            return "";
        }
        Path runPath = dir.resolve("run.sh");
        String run = Files.readString(runPath, StandardCharsets.UTF_8), now = withSetting(run, row, fit);
        if (now == null) return "!" + before + " Its start script in " + dir + " is not as this program wrote it, so it is left as it is; researchzosho model uninstall, then researchzosho model install, sets it up afresh.";
        Files.writeString(runPath, now, StandardCharsets.UTF_8);
        Path props = dir.resolve("plan.properties");
        String plan = Files.readString(props, StandardCharsets.UTF_8).replaceAll("(?m)^ctx=.*$", "ctx=" + fit.row().ctx()).replaceAll("(?m)^parallel=.*$", "parallel=" + fit.row().parallel())
                .replaceAll("(?m)^extra=.*$", Matcher.quoteReplacement("extra=" + fit.row().extra().replace("\n", " ")));
        Files.writeString(props, plan + (plan.endsWith("\n") ? "" : "\n") + sizeLines(fit.placement()), StandardCharsets.UTF_8);
        restartProxy(dir, unitPath(os), out);
        boolean picturesInRam = VISION.containsKey(row.name()) && !fit.picturesOnCard();
        out.println("  " + before + " It is set up again for " + requests(fit.held().parallel()) + (fit.held().batch() != null ? ", reading a long page in smaller pieces" : "")
                + (picturesInRam ? ", with its picture reader in RAM" : "") + ", which the card holds; the model starts so the next time the library needs it.");
        return row.name();
    }

    /** What is said of an install whose model never answered ({@link #neverAnswered}): what it was set up for, what that needs, what the card has. */
    static String staleSaid(Row row, String gpus) {
        Held was = heldOf(row);
        int needs = was.withPicture() >= 0 && row.moe() == null ? was.withPicture() : was.withoutPicture();
        return "The model server of this machine was set up for more than its graphics card holds: " + row.name() + " for " + requests(row.parallel()) + " needs about "
                + gb(Math.ceil(needs / 102.4) / 10) + " GB of the card, which has " + gb(Math.round(cardMiB(gpus) / 1024.0)) + " GB in all, so its model never answered.";
    }

    /**
     * A start script this program wrote, with the model's setting changed to {@code fit}'s: its slots, its batch, where its experts and its
     * picture reader go; everything else as it is. Null when the script is not of the shape this program writes (the slots are not there
     * once, a batch the setting changes is not there).
     */
    static String withSetting(String run, Row row, Fit fit) {
        Matcher slots = Pattern.compile(" -c \\d+ --parallel \\d+ ").matcher(run);
        if (!slots.find() || slots.find()) return null;
        String out = run.replaceFirst(" -c \\d+ --parallel \\d+ ", " -c " + fit.row().ctx() + " --parallel " + fit.row().parallel() + " ");
        out = out.replaceAll(" --cpu-moe| --n-cpu-moe \\d+| --no-mmproj-offload", "");
        if (!out.contains(" --flash-attn on")) return null;
        if (!fit.placement().isEmpty()) out = out.replaceFirst(" --flash-attn on", Matcher.quoteReplacement(" --flash-attn on " + fit.placement()));
        Matcher batch = Pattern.compile("-b \\d+ -ub \\d+").matcher(fit.row().extra());
        if (batch.find()) {
            if (!Pattern.compile("-b \\d+ -ub \\d+").matcher(out).find()) return null;
            out = out.replaceFirst("-b \\d+ -ub \\d+", batch.group());
        }
        return out;
    }

    /**
     * An install of a row whose slot this release changed, still on the slot an earlier one wrote ({@link #SLOTS_BEFORE}): moved to the
     * row's, in the start script and the config and the plan, so one conversation holds the chat. Left as it is when its person chose their
     * own model, or wrote another slot by hand, and when its setting was chosen for its card ({@code setting=card}): that one is never
     * moved back up. True when it rewrote something; the caller restarts the proxy.
     */
    static boolean slotRule(Path dir, PrintStream out) throws IOException {
        if (os == Os.linux && anotherPrograms(dir)) return false;   // another program's model (a home the two share): its slot is that program's
        Map<String, String> m = readPlan(dir);
        if ("card".equals(m.get("setting"))) return false;   // chosen for the card by the measured sizes
        String name = m.getOrDefault("name", "");
        Row row = null; for (Row r : ROWS) if (r.name().equals(name)) row = r;
        String before = SLOTS_BEFORE.get(name);
        if (row == null || before == null || !m.getOrDefault("chosen", "suggested").equals("suggested")) return false;
        String[] b = before.split("/");
        String was = " -c " + b[0] + " --parallel " + b[1] + " ", now = " -c " + row.ctx() + " --parallel " + row.parallel() + " ";
        if (was.equals(now)) return false;
        boolean changed = false;
        for (Path f : List.of(dir.resolve("run.sh"), dir.resolve("config.yaml"))) {
            if (!Files.exists(f)) continue;
            String s = Files.readString(f, StandardCharsets.UTF_8), t = s.replace(was, now);
            if (!t.equals(s)) { Files.writeString(f, t, StandardCharsets.UTF_8); changed = true; }
        }
        if (!changed) return false;
        Path props = dir.resolve("plan.properties");
        if (Files.exists(props)) Files.writeString(props, Files.readString(props, StandardCharsets.UTF_8).replaceAll("(?m)^ctx=.*$", "ctx=" + row.ctx()).replaceAll("(?m)^parallel=.*$", "parallel=" + row.parallel()), StandardCharsets.UTF_8);
        out.println("  The model server of this machine now gives " + row.name() + " " + row.ctx() / row.parallel() + " tokens for a conversation" + (row.parallel() == 1 ? ", one at a time" : "") + ", so the chat's tools and a page fit.");
        return true;
    }

    /** A start script's cores, as this program writes them: the container's {@code --cpuset-cpus=} list, once. */
    private static final Pattern CPUSET = Pattern.compile(" --cpuset-cpus=(\\d+(?:,\\d+)*) ");
    /** And llama.cpp's threads, once: {@code -t N -tb N}, as many as the list has. */
    private static final Pattern THREADS = Pattern.compile(" -t (\\d+) -tb (\\d+)(?![\\d])");

    /**
     * An install whose model runs its experts on the processor, on the cores an earlier release chose for it, moved to the cores this release
     * chooses ({@link #fastCores}) when the two differ: in its start script (Linux), the cores its container may run on and llama.cpp's
     * threads, and nothing else, said in a line; the caller starts the proxy again so that the model starts on them. Until 2026-12-04 the
     * cores were chosen by their top frequency alone, which took a processor's efficiency cores where they ran at 86 % of the performance
     * cores' speed. Left as it is when the start script is not of the shape this program writes (cores written by hand: a list that is not
     * the program's form, or threads that are not as many as the cores), when it is another program's, and when no cores can be read now.
     * True when it rewrote the script.
     */
    static boolean coresRule(Path dir, PrintStream out) throws IOException {
        if (os != Os.linux || anotherPrograms(dir)) return false;
        Path runPath = dir.resolve("run.sh");
        if (!Files.isRegularFile(runPath)) return false;
        String run = Files.readString(runPath, StandardCharsets.UTF_8);
        Matcher set = CPUSET.matcher(run), threads = THREADS.matcher(run);
        if (!set.find() || !threads.find()) return false;
        String list = set.group(1);
        int had = list.split(",").length;
        if (CPUSET.matcher(run).results().count() != 1 || THREADS.matcher(run).results().count() != 1 || set.end(1) > threads.start()
                || !threads.group(1).equals(String.valueOf(had)) || !threads.group(2).equals(String.valueOf(had))) return false;
        List<Integer> cores = fastCores();
        String now = String.join(",", cores.stream().map(String::valueOf).toList());
        if (cores.isEmpty() || now.equals(list)) return false;
        String moved = run.substring(0, set.start(1)) + now + run.substring(set.end(1), threads.start()) + " -t " + cores.size() + " -tb " + cores.size() + run.substring(threads.end());
        Files.writeString(runPath, moved, StandardCharsets.UTF_8);
        String name = readPlan(dir).getOrDefault("name", "the model");
        out.println("  The model server of this machine now gives " + name + " the processor's " + cores.size() + " fast cores, where an earlier version gave it " + had
                + ": on a processor with fast and slow cores, the slow ones hold back how fast the model writes.");
        return true;
    }

    /** The proxy started again after {@link #coresRule} moved the model to its cores, so that a model loaded on the old ones is let go; the model's name. */
    private static String onNewCores(Path dir, PrintStream out) throws Exception {
        restartProxy(dir, unitPath(os), out);
        return readPlan(dir).getOrDefault("name", "");
    }

    /** A config with the ttl of the model {@code name}'s block set to {@code seconds}. */
    static String withTtl(String y, String name, int seconds) {
        return Pattern.compile("(?m)^(  \"" + Pattern.quote(name) + "\":\\n(?:    .*\\n)*?)    ttl: \\d+$").matcher(y).replaceFirst("$1    ttl: " + seconds);
    }

    /** Where the number of the llama-swap this program started on Windows is kept. */
    static final String SWAP_PID = "llama-swap.pid";

    /** The running processes that are a llama-swap by their program's name; whose they are is told by their command line. A test gives its own. */
    static final Supplier<List<Long>> SWAPS_RUNNING = () -> ProcessHandle.allProcesses().filter(h -> h.info().command().orElse("").toLowerCase(Locale.ROOT).contains("llama-swap")).map(ProcessHandle::pid).toList();
    static volatile Supplier<List<Long>> SWAPS = SWAPS_RUNNING;

    /**
     * The llama-swap this program started on Windows, stopped with the model servers it started (its process tree), by the number kept
     * when it was started, and only when that process is proven to be it ({@link ProcessProof}): it started no later than the number was
     * kept, and its command line is llama-swap's with this program's own config file. Never by its name: a llama-swap the person runs
     * themselves is left alone. "" when nothing else holds the proxy's port afterwards; else a sentence that says so.
     */
    static String stopOurProxy(Path dir) {
        Path kept = dir.resolve(SWAP_PID);
        String config = dir.resolve("config.yaml").toString();
        Predicate<List<String>> ours = w -> String.join(" ", w).toLowerCase(Locale.ROOT).contains("llama-swap") && String.join(" ", w).contains(config);
        try {
            Long pid = Files.isRegularFile(kept) ? Long.parseLong(Files.readString(kept, StandardCharsets.UTF_8).strip()) : null;
            if (pid != null && ProcessProof.proven(pid, kept, ours))
                runner.run(List.of("taskkill", "/pid", String.valueOf(pid), "/t", "/f"));
            if (pid == null)   // an install from a release before the number was kept (ROB 13): a llama-swap whose command line names this program's own config is ours
                for (long other : SWAPS.get()) if (other != ProcessHandle.current().pid() && ours.test(ProcessProof.words(other))) runner.run(List.of("taskkill", "/pid", String.valueOf(other), "/t", "/f"));
            Files.deleteIfExists(kept);
        } catch (Exception e) { /* nothing proven, nothing stopped */ }
        return health.test(URL) ? "A model proxy this program did not start answers at " + URL + " (a llama-swap you started yourself?), so it was left alone; stop it, then run researchzosho model install again." : "";
    }

    /**
     * What `model install --guard` says when, with no model server of this program's in its folder, something already answers at the
     * proxy's address: another program's model server, which may be the one the library uses (a plain `model install` uses it as it is).
     */
    static final String GUARD_PORT_TAKEN = "A model server this program did not set up already answers at " + URL + ", and this program does not change another program's server, "
            + "so no guard model was set up and nothing was changed. A guard model can be set up with this same command on another machine that this library uses as its "
            + "helpers machine, and the library finds it there by itself; or page_guard_drive and page_guard_model can name a guard model's server.";

    public static String status() {
        StringBuilder b = new StringBuilder();
        String drive = Config.get("RESEARCHZOSHO_DRIVE");
        b.append("  drive: ").append(drive == null || drive.isBlank() ? "(unset)" : drive).append('\n');
        Path cfg = dir().resolve("config.yaml");
        if (!Files.exists(cfg)) {
            b.append("  no model server of this machine's own (`researchzosho model install` sets one up)\n");
            String last = lastTry();
            if (last != null) b.append("  last try: ").append(last).append('\n');
            return b.toString();
        }
        String name = "?";
        boolean only = false;   // `model install --guard`: the guard alone, no model and no embeddings server of this machine's
        try {
            String y = Files.readString(cfg, StandardCharsets.UTF_8);
            only = "true".equals(readPlan(dir()).get("guard_only"));
            Matcher m = Pattern.compile("\"([^\"]+)\":\\s*\\n\\s*cmd:").matcher(y);
            name = m.find() ? m.group(1) : "?";
            Matcher t = Pattern.compile("ttl:\\s*(\\d+)").matcher(y);
            if (only) b.append("  model: none here; this machine serves the guard model alone (researchzosho model install --guard)\n");
            else b.append("  model: ").append(name).append(" on ").append(backend()).append(settingSaid(readPlan(dir()))).append(t.find() ? ", stops after " + (Integer.parseInt(t.group(1)) / 60) + " idle minutes" : "").append('\n');
            Matcher et = Pattern.compile("(?m)^  \"" + EMBED_NAME + "\":\\n(?:    .*\\n)*?    ttl: (\\d+)$").matcher(y);
            int embedTtl = et.find() ? Integer.parseInt(et.group(1)) : 0;
            b.append("  embeddings: ").append(y.contains("\"" + EMBED_NAME + "\":") ? Embed.MODEL + " beside it at the same address, model name \"" + EMBED_NAME + "\", " + (embedTtl == 0 ? "never idles out" : "stops after " + embedTtl / 60 + " idle minutes")
                    : only ? "none here: this machine serves the guard model alone (RESEARCHZOSHO_EMBED can point elsewhere)"
                    : "no-room".equals(readPlan(dir()).get("embed")) ? "none beside it: " + EMBED_GAVE_WAY + " (RESEARCHZOSHO_EMBED can point elsewhere)"
                    : embedNone(embedFor(os))).append('\n');
        } catch (IOException e) { b.append("  config unreadable: ").append(e.getMessage()).append('\n'); }
        b.append("  guard: ").append(guardSaid()).append('\n');
        b.append("  network: ").append(wayOutSaid()).append('\n');
        boolean up = health.test(URL);
        b.append("  proxy at ").append(URL).append(": ").append(up ? "answers" : "does not answer (service " + serviceState() + "; log: " + logHint() + ")").append('\n');
        if (up) {
            try {
                String running = loaded.apply(URL);
                boolean modelUp = running.contains("\"model\":\"" + name + "\""), embedUp = running.contains("\"model\":\"" + EMBED_NAME + "\""), guardUp = running.contains("\"model\":\"" + GUARD_NAME + "\"");
                if (only) b.append("  loaded now: ").append(guardUp ? "the guard model, yes (the memory is in use)" : "the guard model, no (the memory is free; the next page to check starts it)").append('\n');
                else b.append("  loaded now: ").append(modelUp ? "the model, yes (the memory is in use)" : "the model, no (the memory is free; the next request starts it)").append(embedUp ? "; the embeddings server, yes" : "").append(guardUp ? "; the guard model, yes" : "").append('\n');
            } catch (Exception ignored) { }
        }
        return b.toString();
    }

    /**
     * The status's words for the setting an install runs its model at, from its plan: ", for two requests at once of up to 32,768 tokens
     * each", and when the setting was chosen for the card and its picture reader is in RAM, that; "" when the plan does not say.
     */
    static String settingSaid(Map<String, String> m) {
        int ctx = parseInt(m.get("ctx"), 0), parallel = parseInt(m.get("parallel"), 0);
        if (ctx <= 0 || parallel <= 0) return "";
        String tokens = String.format(Locale.ROOT, "%,d", ctx / parallel);
        return ", for " + requests(parallel) + " of up to " + tokens + " tokens" + (parallel == 1 ? "" : " each")
                + (m.getOrDefault("placement", "").contains("--no-mmproj-offload") ? ", pictures read from RAM" : "");
    }

    /** The status's words for an install with no embeddings server beside its model: why none, or that its model could not be fetched yet. */
    static String embedNone(EmbedFor e) {
        return e.tag() == null ? "none beside it: " + e.whyNot() + " (RESEARCHZOSHO_EMBED can point elsewhere)"
                : "none yet: its model could not be fetched when the model server was set up; the library tries again each time its service starts (RESEARCHZOSHO_EMBED can point elsewhere)";
    }

    /** Whether this machine's install serves the guard model alone ({@code model install --guard}): its plan says so. */
    static boolean guardOnly() {
        try { return "true".equals(readPlan(dir()).get("guard_only")); } catch (Exception e) { return false; }
    }

    /**
     * The guard on this machine's model server, in a sentence for `model status`: beside the model and since when it was proven; none,
     * and why (page_guard_drive off, no room on the card, taken out again and why, an install from before the guard). When the library's
     * guard, or its having none, is not this server's ({@link GuardFound#account}): the line says it is this machine's model server, and the
     * library's guard follows in a clause (until 2026-12-04 a laptop whose library used the guard beside its model on another machine was
     * told "none: the card has no room …, so the model checks each page alone").
     */
    static String guardSaid() {
        try {
            if (PageGuard.off()) return "off (page_guard_drive off): the model checks each page alone";
            Path dir = dir();
            Map<String, String> m = readPlan(dir), g = guardState(dir);
            String tried = g.getOrDefault("guard_tried", "?"), gb = String.format(Locale.ROOT, "%.1f", GUARD_GB);
            GuardFound.Account a = GuardFound.account();
            if (a.thisMachines()) {
                if (guardInConfig()) return "Qwen3Guard " + ("true".equals(m.get("guard_only")) ? "alone on this machine's card" : "beside the model") + " at " + URL + ", model name \"" + GUARD_NAME + "\": it reads each page first, so the model is asked fewer questions"
                        + ("proven".equals(g.get("guard")) ? " (tried on " + tried + ")" : "");
                if (setUpByAnother(dir)) return "none of this program's: another program set the model server up, and this one adds nothing to it";
                return switch (g.getOrDefault("guard", "")) {
                    case "no-room" -> "none: the card has no room beside the model for it (about " + gb + " GB), so the model checks each page alone";
                    case "taken-out" -> "none: it was tried on " + tried + " and taken out again, because " + g.getOrDefault("guard_reason", "?") + "; researchzosho model install tries again";
                    default -> "none yet: the next start of the library's service adds it when the card has room (or now: researchzosho model install)";
                };
            }
            String here = guardInConfig() ? "Qwen3Guard " + ("true".equals(m.get("guard_only")) ? "alone on this machine's card" : "beside the model") + " at " + URL + ", model name \"" + GUARD_NAME + "\"" + ("proven".equals(g.get("guard")) ? " (tried on " + tried + ")" : "")
                    : setUpByAnother(dir) ? "none of this program's: another program set the model server up, and this one adds nothing to it"
                    : switch (g.getOrDefault("guard", "")) {
                        case "no-room" -> "none on this machine's model server: its card has no room beside its model for it (about " + gb + " GB)";
                        case "taken-out" -> "none on this machine's model server: it was tried there on " + tried + " and taken out again, because " + g.getOrDefault("guard_reason", "?") + " (researchzosho model install tries again)";
                        default -> "none yet on this machine's model server: the next start of the library's service adds it when its card has room (or now: researchzosho model install)";
                    };
            return here + "; " + libraryGuardSaid(a);
        } catch (Exception e) { return "could not be read (" + e.getMessage() + ")"; }
    }

    /** The library's guard, in the clause `model status` adds when it is not this machine's model server's. */
    static String libraryGuardSaid(GuardFound.Account a) {
        return switch (a.state()) {
            case GuardFound.SET -> "the library's pages are screened by the guard model " + a.model() + " at " + a.at() + ", which page_guard_drive and page_guard_model name";
            case GuardFound.FOUND -> switch (a.where()) {
                case GuardFound.ON_HELPERS -> "the library's pages are screened by the guard the helpers machine serves, at " + a.at();
                case GuardFound.ON_THIS_MACHINE -> "the library's pages are screened by the guard on this machine's card, at " + a.at();
                default -> "the library's pages are screened by the guard beside its model at " + a.at();
            };
            default -> switch (a.why()) {
                case GuardFound.HALF -> "the library uses none: page_guard_drive names a server, but page_guard_model names no model on it, so its model checks each page alone";
                case GuardFound.LISTS_NONE -> "the library's model server at " + a.server() + " serves none, so its model checks each page alone";
                case GuardFound.NOT_KNOWN -> "the library uses no guard model now: " + a.silentSaid();
                default -> "the library uses no guard model, so its model checks each page alone";
            };
        };
    }

    /**
     * `model install --guard`: the guard model on this machine, for a library whose model is elsewhere (a hosted model, another machine).
     * Where this machine already has a model server of this program's, the guard goes beside its model (tried again whatever was decided
     * before). Else the proxy is set up with the guard alone, on this machine's card, with no way out to the network on Linux as the model's
     * install is; the library's model setting does not change, and the library finds the guard by itself. A machine with no card gets one
     * plain sentence, and nothing is set up. The guard's name on success, else "!why".
     */
    static String installGuard(PrintStream out) {
        try {
            if (!Helpers.localAllowed()) return "!" + Helpers.localRefusedSaid("the guard model");
            if (PageGuard.off()) return "!page_guard_drive is set to off, so no guard model is set up. To set one up, clear that first: researchzosho settings set page_guard_drive \"\"";
            Path dir = dir();
            if (Files.isRegularFile(dir.resolve("config.yaml"))) {
                if (!health.test(URL)) return "!the model server of this machine does not answer at " + URL + ", so the guard model was not added beside it; start it, then give this command again (" + logHint() + ")";
                String r = upgrade(out, true, true);
                if (guardInConfig()) return GUARD_NAME;
                return "!" + (r.startsWith("!") ? r.substring(1) : "no guard model was added; researchzosho model status says why");
            }
            // no model server of this program's in its folder, and still something answers at the proxy's address: another program's, which
            // is left exactly as it is (nothing written, run, started, stopped or fetched)
            if (health.test(URL)) return "!" + GUARD_PORT_TAKEN;
            String card = guardCardMissing();
            if (card != null) return "!" + card;
            Files.createDirectories(dir);
            String tools = fetchTools(dir, out);
            if (!tools.isEmpty()) return tools;
            String fetched = fetchGuard(modelsDir(), out);
            if (!fetched.isEmpty()) return "!" + fetched;
            Chrome c = Chrome.now();
            String build = os == Os.linux ? gpu().build() : "";
            Shut shut = null;
            String openWhy = null, reason = null;
            if (os == Os.linux) {
                if (openAsked()) openWhy = "asked";
                else {
                    String images = fetchImages(build, null, out);
                    Made made = images.isEmpty() ? makeNetwork() : new Made(null, c.t("a program it runs could not be fetched ({0})", images));
                    shut = made.shut();
                    if (shut == null) { openWhy = "unproven"; reason = made.why(); }
                }
            }
            Plan earlier = guardOnlyPlan(os, dir, unitPath(os), "all", build, null), p = shut == null ? earlier : guardOnlyPlan(os, dir, unitPath(os), "all", build, shut);
            Files.writeString(dir.resolve("plan.properties"), "# ResearchZosho: what `model install --guard` set up: the guard model alone\nguard_only=true\ngpus=all\nshare=false\n"
                    + (os != Os.linux ? "" : shut != null ? shutProperties(shut, false, false) : openProperties(openWhy, reason)), StandardCharsets.UTF_8);
            writeFiles(dir, filesOf(p));
            writeUnit(dir, p);
            String started = startService(os, p);
            if (!started.isEmpty()) return started;
            if (!answersWithin(30)) return "!the proxy did not answer at " + URL + " within 30 s: " + logHint();
            String bad = proveGuard(null);
            if (!bad.isEmpty()) { uninstall(true); return "!The guard model did not work on this machine, because " + bad + ", so it was removed again. Pages are checked by the model as before."; }
            if (shut != null) {   // no way out: an outside address another container reaches is not reached from inside the guard's
                String why = guardHasNoWayOut(build);
                if (why == null) rewriteNet(dir, shutProperties(shut, true, false));
                else {
                    writeFiles(dir, filesOf(earlier));
                    restartProxy(dir, unitPath(os), out);
                    removeNetwork();
                    rewriteNet(dir, openProperties("unproven", why));
                    out.println("  " + c.t("The model server could not be set up with no way out to the network on this machine, because {0}. It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install", why));
                }
            } else if (os == Os.linux && openWhy != null)
                out.println("  " + (openWhy.equals("asked") ? c.t("The setting {0} is open, so the model server is set up able to reach the network, as earlier versions did.", settingName())
                        : c.t("The model server could not be set up with no way out to the network on this machine, because {0}. It is set up the way earlier versions did, so it can reach the network. To try again: researchzosho model install", reason)));
            recordGuard(dir, "proven", "");
            GuardFound.forget();
            out.println("  " + addedSaid(true));
            out.println("  The guard model starts by itself when a page is to be checked, and stops again after " + ModelsAwake.embedIdleMinutes() + " minutes with nothing to do. The library's own model is not changed.");
            return GUARD_NAME;
        } catch (Exception e) { return "!" + e.getMessage(); }
    }

    /** Why the guard cannot run on this machine's card, in plain words; null when it can. */
    static String guardCardMissing() {
        if (os == Os.linux && gpu().kind() == Gpu.Kind.none)
            return "This machine has no graphics card, so the guard model is not set up here. Pages are checked by the model as before.";
        String why = unsupported();
        if (why != null && !why.startsWith("about ")) return "The guard model is not set up here, because " + why + ". Pages are checked by the model as before.";
        if (budgetGb() < GUARD_GB) return "The graphics card of this machine has too little memory for the guard model (it needs about " + String.format(Locale.ROOT, "%.1f", GUARD_GB) + " GB), so it is not set up here. Pages are checked by the model as before.";
        return null;
    }

    /** The guard's container with no way out, tried as the model's is ({@link #prove}): null when an outside address another container reaches is not reached from inside it, else why. */
    static String guardHasNoWayOut(String build) throws Exception {
        String image = "ghcr.io/ggml-org/llama.cpp:" + imageOf(build);
        Result control = runner.run(List.of("docker", "run", "--rm", "--entrypoint", "curl", image, "-4", "-sS", "-o", "/dev/null", "-m", "15", "-A", "researchzosho.org", "-w", "%{remote_ip}", OUTSIDE));
        Matcher at = IPV4.matcher(control.out());
        String number = null;
        while (at.find()) if (at.group(5) == null) number = at.group();
        if (control.code() != 0 || number == null) return Chrome.now().t("no container on this machine reached an outside address just now, so it could not be tried ({0})", firstLine(control.out()));
        if (asker.guard(URL, 300).startsWith("!")) return "the guard model did not answer";
        return reaches(GUARD_CONTAINER, number);
    }

    /** Unload the model now (the proxy stays; the next request starts it again). */
    public static String stop() {
        try {
            HttpClient c = PROBE_HTTP;
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(URL + "/unload")).timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() < 300 ? "unloaded; the memory is free" : "!the proxy answered " + r.statusCode();
        } catch (Exception e) { return "!no proxy answers at " + URL; }
    }

    /** Remove the service and the proxy; the model files in ~/models stay; the drive goes back to what it was before install. */
    public static String uninstall() { return uninstall(false); }

    public static String uninstall(boolean force) {
        StringBuilder said = new StringBuilder();   // what is said of a llama-swap this program did not start, before the rest
        try {
            // a model server another program set up in this folder (CodeZaiku's, in a home the two share) is that program's: it stays, and only
            // what this program put beside it goes
            if (setUpByAnother(dir())) return leaveAnothers();
            boolean only = guardOnly();   // read before the plan goes with the rest
            String sib = siblingDrive();
            if (!force && URL.equals(sib)) return "!CodeZaiku's settings also point at this proxy (" + Path.of(home(), ".codezaiku", "config") + "); point it elsewhere first, or pass --force";
            Path d = dir();
            // a model server of this program's is set up here: its service, or its config; else at most what an install that failed kept
            boolean had = Files.isRegularFile(unitPath(os)) || Files.isRegularFile(d.resolve("config.yaml"));
            boolean shut = false;
            try { shut = os == Os.linux && Files.exists(d.resolve("plan.properties")) && shutOf(readPlan(d)) != null; } catch (IOException | RuntimeException ignored) { }
            String left = removeService();
            if (!left.isEmpty()) said.append(left).append(' ');
            if (shut) removeNetwork();   // the network with no way out goes with the install that made it
            String restored = settingsBack(d);
            foldersBack(d);   // read before the folder's own files go
            String linger = lingerBack();   // this model server's unit is gone (removeService): when no service of this program's is left, linger goes back
            String what = had ? (only ? "removed the guard model's service and proxy; its file in " + modelsDir() + " stays" : "removed the service and the proxy; the model files in " + modelsDir() + " stay")
                    : Files.isDirectory(d) ? "no model server of this program's is set up here; what an install or an uninstall before this one left in " + d + " is removed, and the model files in " + modelsDir() + " stay"
                    : "no model server of this program's is set up here, so there was nothing to remove";
            return said + what + restored + removeOwn(d) + (linger.isEmpty() ? "" : ". " + linger);
        } catch (Exception e) { return "!" + e.getMessage(); }
    }

    /**
     * The drive, its model and the embeddings setting put back to what they were before this program's model server was set up (its file
     * {@code previous}), each one that still points at it: what uninstall does, and an install that failed where one of this program's
     * was set up before it. The words that say it, each after "; "; "" when none pointed at it.
     */
    static String settingsBack(Path d) throws IOException {
        String restored = "";
        Path prev = d.resolve("previous");
        if (Files.exists(prev)) {
            String[] lines = Files.readString(prev, StandardCharsets.UTF_8).split("\n", -1);
            String drive = lines.length > 0 ? lines[0].strip() : "", model = lines.length > 1 ? lines[1].strip() : "", embed = lines.length > 2 ? lines[2].strip() : "";
            if (URL.equals(Config.get("RESEARCHZOSHO_DRIVE"))) {   // still pointing at the proxy being removed: put the old address back
                Config.set("RESEARCHZOSHO_DRIVE", drive.isEmpty() ? "http://localhost:8200" : drive);
                Config.set("RESEARCHZOSHO_MODEL", model.isEmpty() ? "local-model" : model);
                restored = "; the drive is back to " + (drive.isEmpty() ? "its default" : drive);
            }
            if (URL.equals(Config.stored("RESEARCHZOSHO_EMBED"))) {   // the file, not the environment: what install wrote
                boolean none = embed.isEmpty() || embed.equalsIgnoreCase("off") || embed.equalsIgnoreCase("none");
                Config.set("RESEARCHZOSHO_EMBED", none ? "off" : embed);
                restored += "; embeddings " + (none ? "off (search by words)" : "back to " + embed);
            }
        }
        return restored;
    }

    /** The files an install of this program makes in its folder, by name: what an uninstall removes, and nothing else. */
    static final List<String> OWN_FILES = List.of("config.yaml", "run.sh", "run-embed.sh", "run-guard.sh", "upgrade.lock", GUARD_STATE, "plan.properties", "previous", "llama-swap", "llama-swap.exe",
            "LICENSE.md", "README.md", "start.ps1", "llama-swap.log", "llama-swap.err", SWAP_PID, FOLDERS_MADE, LAST_TRY, START_LOG);

    /** Whether a name in the folder is one this program made: one of {@link #OWN_FILES}, a download of its own (an archive, a part), or its llama.cpp folder. */
    static boolean ownName(String name) {
        return OWN_FILES.contains(name) || name.equals("llama") || name.endsWith(".part") || name.startsWith("llama-swap_" + SWAP_VERSION + "_") || name.startsWith("llama-" + LLAMA_BUILD + "-bin-");
    }

    /**
     * What this program made in its folder removed, and the folder when nothing is left in it. A file another program wrote there stays,
     * and so does the folder then. "" when the folder is gone; else the words that say what stays.
     */
    static String removeOwn(Path d) throws IOException {
        if (!Files.isDirectory(d)) return "";
        List<String> stays = new ArrayList<>();
        int held = 0;
        for (int attempt = 0; attempt < REMOVE_TRIES; attempt++) {
            stays.clear();
            held = 0;
            try (Stream<Path> in = Files.list(d)) {
                for (Path p : in.sorted().toList()) {
                    String name = p.getFileName().toString();
                    if (!ownName(name)) { stays.add(name); continue; }
                    held += heldIn(p);
                }
            }
            if (held == 0 || attempt == REMOVE_TRIES - 1) break;
            // a model program that was only just stopped holds its files a moment longer on Windows: wait a second, then try them again
            try { Thread.sleep(SECOND_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        if (held > 0) return "; " + held + (held == 1 ? " file" : " files") + " of it in " + d + " could not be removed yet, because a program that was just stopped still holds "
                + (held == 1 ? "it" : "them") + ": give this command again in a moment";
        if (stays.isEmpty()) { Files.deleteIfExists(d); return ""; }
        return "; the folder " + d + " stays, since it holds what this program did not make (" + String.join(", ", stays) + ")";
    }

    /**
     * How many times, a second apart, the uninstall tries what it could not delete. A model program stopped a moment before still holds
     * its files on Windows: on 2026-12-03 a `model uninstall` given right after the model had answered could not delete the DLLs of
     * llama.cpp, then failed on the folder that was not empty, said only the folder's path and ended with 1; a second one a minute later
     * removed them.
     */
    static final int REMOVE_TRIES = 8;

    /** How a file or an empty folder is deleted. A seam: a test holds a file as a program on Windows does. */
    interface Deleter { void delete(Path p) throws IOException; }
    static volatile Deleter deleter = Files::deleteIfExists;

    /** Deletes {@code p}, a file or a folder with all in it; the number of files and folders of it that could not be deleted. */
    static int heldIn(Path p) {
        int[] held = {0};
        try {
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                try (var s = Files.walk(p)) { s.sorted(Comparator.reverseOrder()).forEach(q -> { try { deleter.delete(q); } catch (IOException e) { if (!Files.isDirectory(q, LinkOption.NOFOLLOW_LINKS)) held[0]++; } }); }
            } else deleter.delete(p);
        } catch (IOException e) { held[0]++; }
        return held[0];
    }

    /**
     * Whether the model server in this folder was set up by another program (a home the two share): on Linux its start script starts
     * another program's container; on macOS this program's launch agent is not there; on Windows the start script is not this program's.
     */
    static boolean setUpByAnother(Path dir) throws IOException {
        return switch (os) {
            case linux -> anotherPrograms(dir);
            case macos -> Files.isRegularFile(dir.resolve("config.yaml")) && !Files.isRegularFile(unitPath(Os.macos));
            case windows -> Files.isRegularFile(dir.resolve("start.ps1")) && !Files.readString(dir.resolve("start.ps1"), StandardCharsets.UTF_8).startsWith("# ResearchZosho");
        };
    }

    /** A config with this program's embeddings server taken out: its entry, and its group (with the groups line, when it was the only one). */
    static String withoutEmbed(String y) {
        String head = "  \"" + EMBED_NAME + "\":\n";
        int at = y.indexOf(head);
        String out = at < 0 ? y : y.substring(0, at) + y.substring(blockEnd(y, at + head.length()));
        out = out.replaceFirst("(?m)^  \"embedding\":\\n(?:    .*\\n)*", "");
        return out.replaceFirst("(?m)^groups:\\n(?!  )", "");
    }

    /** A config with the guard taken out: its entry, and its group (with the groups line, when it was the only one). */
    static String withoutGuard(String y) {
        String head = "  \"" + GUARD_NAME + "\":\n";
        int at = y.indexOf(head);
        String out = at < 0 ? y : y.substring(0, at) + y.substring(blockEnd(y, at + head.length()));
        out = out.replaceFirst("(?m)^  \"" + GUARD_GROUP + "\":\\n(?:    .*\\n)*", "");
        return out.replaceFirst("(?m)^groups:\\n(?!  )", "");
    }

    /** Whether a config has the guard in it. */
    static boolean hasGuard(String y) { return y != null && y.contains("\n  \"" + GUARD_NAME + "\":\n"); }

    /**
     * A config with the guard's entry and group added and nothing else changed: the entry before the groups, the group at the end of them
     * (before whatever comes after them in a config another program wrote), a groups line made when there is none.
     */
    static String withGuardAdded(String y, String entry, String group) {
        String body = y.endsWith("\n") ? y : y + "\n";
        Matcher g = Pattern.compile("(?m)^groups:[ \\t]*$").matcher(body);
        if (!g.find()) return body + entry + "groups:\n" + group;
        Matcher after = Pattern.compile("(?m)^\\S").matcher(body);
        int end = after.find(g.end()) ? after.start() : body.length();
        return body.substring(0, g.start()) + entry + body.substring(g.start(), end) + group + body.substring(end);
    }

    /**
     * `model uninstall` where another program set the model server up: that server, its files, its service and its network stay, and the
     * library goes on using it. What this program put beside it goes: its embeddings server's entry in the config (the proxy is started
     * again to read it, on Linux), its start script, its container, and its own network with no way out; the embeddings setting goes back
     * to what it was.
     */
    static String leaveAnothers() throws Exception {
        Path d = dir(), cfg = d.resolve("config.yaml");
        boolean removed = false, ownNetwork = false;
        for (Path script : List.of(d.resolve("run-embed.sh"), d.resolve("run-guard.sh"))) {   // the embeddings server's and the guard's: this program's
            if (!Files.isRegularFile(script) || !List.of(EMBED_CONTAINER, GUARD_CONTAINER).contains(containerOf(script, null))) continue;
            ownNetwork |= Files.readString(script, StandardCharsets.UTF_8).contains("--network " + NETWORK + " ");
            Files.delete(script);
            removed = true;
        }
        if (Files.isRegularFile(cfg)) {
            String y = Files.readString(cfg, StandardCharsets.UTF_8), without = withoutGuard(withoutEmbed(y));
            if (!without.equals(y)) {
                Files.writeString(cfg, without, StandardCharsets.UTF_8);
                removed = true;
                if (os == Os.linux) runner.run(List.of("systemctl", "--user", "restart", proxyUnit()));   // the proxy rereads its config only on a restart
            }
        }
        if (os == Os.linux && removed) { if (ownNetwork) removeNetwork(); else { runner.run(List.of("docker", "stop", EMBED_CONTAINER)); runner.run(List.of("docker", "stop", GUARD_CONTAINER)); } }
        Files.deleteIfExists(d.resolve("upgrade.lock"));   // this program's, made by its upgrade in that folder
        String restored = "";
        if (URL.equals(Config.stored("RESEARCHZOSHO_EMBED"))) {   // the file, not the environment: what this program's upgrade wrote
            String[] lines = Files.isRegularFile(d.resolve("previous")) ? Files.readString(d.resolve("previous"), StandardCharsets.UTF_8).split("\n", -1) : new String[0];
            String embed = lines.length > 2 ? lines[2].strip() : "";
            boolean none = embed.isEmpty() || embed.equalsIgnoreCase("off") || embed.equalsIgnoreCase("none") || embed.equals(URL);
            Config.set("RESEARCHZOSHO_EMBED", none ? "off" : embed);
            restored = "; embeddings " + (none ? "off (search by words)" : "back to " + embed);
        }
        return "the model server in " + d + " is another program's, so it stays and the library goes on using it"
                + (removed ? "; this program's embeddings server beside it is removed" : "; nothing of this program's was beside it") + restored;
    }

    /**
     * `model use <address> [<model>]`: point the library at another model server now. The server is asked what it serves and the model
     * is asked to reply before anything is changed; then the settings are written, and the running service takes the new model for its
     * next run and its next question (a run going now finishes on the model it started with). Nothing to restart.
     */
    static int use(String address, String name, Setup.Probe probe, PrintStream out) throws IOException {
        if (address == null || address.isBlank()) { out.println("usage: researchzosho model use <address> [<model>]   for example: researchzosho model use http://192.168.1.20:8080 qwen3.8-27b"); return 2; }
        String base = Config.driveBase(address.strip());
        String key = Setup.local(base) ? null : Config.get("RESEARCHZOSHO_API_KEY");
        List<String> ids = probe.models(base, key);
        if (ids == null) { out.println("  No model server answers at " + base + ". Nothing was changed."); return 1; }
        String model = name == null || name.isBlank() ? null : name.strip();
        if (model == null) {
            if (ids.size() == 1) model = ids.get(0);
            else if (!ids.isEmpty()) {
                out.println("  The server at " + base + " serves " + ids.size() + " models. Name the one to use:");
                for (String id : ids) out.println("    researchzosho model use " + base + " " + id);
                out.println("  Nothing was changed.");
                return 2;
            }
        } else if (!ids.isEmpty() && !ids.contains(model)) {
            out.println("  The server at " + base + " does not serve a model called " + model + ". It serves: " + String.join(", ", ids) + ". Nothing was changed.");
            return 1;
        }
        String hello = probe.chat(base, model == null ? "local-model" : model, key);
        if (hello.startsWith("!")) { out.println("  The server answered, but the model did not reply (" + hello.substring(1) + "). Nothing was changed."); return 1; }
        ModelEntries.put(ModelEntries.DEFAULT, base, model, null, null, null, null);   // the one operation that sets the default: the Settings page and the chat's "make X the default" go through it too
        out.println("  The library now uses " + (model == null ? "the model" : model) + " at " + base + ". The service takes it for its next research run and its next question; a run going now finishes on the model it started with.");
        return 0;
    }

    /** `model …` from the command line: install [--file F] [--gpu N] [--idle-minutes N] [--share] | status | stop | uninstall. */
    public static int command(String[] a, int from, PrintStream out) {
        String op = a.length > from ? a[from] : "status";
        switch (op) {
            case "install" -> {
                if (!Helpers.localAllowed()) { out.println(Helpers.localRefusedSaid("a model server")); return 1; }
                Path file = null; Row named = null; String gpus = "all"; int idle = idleSet() != null ? idleSet() : DEFAULT_IDLE_MINUTES; boolean share = false, own = false, guardAlone = false;
                for (int i = from + 1; i < a.length; i++) {
                    switch (a[i]) {
                        case "--file" -> file = Path.of(a[++i]);
                        case "--gpu" -> gpus = a[++i];
                        case "--idle-minutes" -> idle = Integer.parseInt(a[++i]);
                        case "--share" -> share = true;
                        case "--own" -> own = true;
                        case "--guard" -> guardAlone = true;
                        default -> {
                            if (!a[i].startsWith("-") && named == null && file == null) {
                                for (Row row : ROWS) if (row.name().equalsIgnoreCase(a[i].strip())) named = row;
                                if (named == null) { out.println("  No measured model is called " + a[i] + ". Measured ones: " + String.join(", ", ROWS.stream().map(Row::name).toList())); return 2; }
                            } else {
                                out.println("usage: researchzosho model install [<name>] [--own] [--file <gguf>] [--gpu <index>] [--idle-minutes N] [--share] | model install --guard"); return 2;
                            }
                        }
                    }
                }
                if (guardAlone) {
                    String g = installGuard(out);
                    if (g.startsWith("!")) { out.println("  " + g.substring(1)); return 1; }
                    return 0;
                }
                String r = install(file, named, gpus, idle, share, own, out);
                if (r.startsWith("!")) { out.println("  The model could not be set up: " + r.substring(1)); return 1; }
                out.println("  The library now uses the model " + r + " at " + Config.get("RESEARCHZOSHO_DRIVE") + ". To see how it is doing: researchzosho model status");
                return 0;
            }
            case "status" -> { out.print(status()); String n = suggestionNotice(); if (!n.isEmpty()) out.println("  " + n); return 0; }
            case "upgrade" -> {   // what the service's start does, for a machine that serves only the model (`update now` runs it there)
                if (!Files.exists(dir().resolve("config.yaml"))) { out.println("  No model server of this program's is set up on this machine, so there is nothing to bring up to this version."); return 0; }
                String r = upgrade(out, true, false);
                String what = guardOnly() ? "The guard model's server of this machine" : "The model server of this machine";
                if (r.startsWith("!")) { out.println("  " + what + " was not brought up to this version: " + r.substring(1)); return 1; }
                out.println("  " + what + (r.isEmpty() ? " is up to this version." : " is brought up to this version."));
                return 0;
            }
            case "stop" -> { String r = stop(); out.println("  " + (r.startsWith("!") ? r.substring(1) : r)); return r.startsWith("!") ? 1 : 0; }
            case "uninstall" -> { String r = uninstall(a.length > from + 1 && a[from + 1].equals("--force")); out.println("  " + (r.startsWith("!") ? r.substring(1) : r)); return r.startsWith("!") ? 1 : 0; }
            case "check" -> { return check(out); }
            case "switch" -> {
                String r = switchTo(a.length > from + 1 ? a[from + 1] : null, out);
                // a switch is an uninstall and an install: when the install failed after the uninstall, the model was changed, to none
                if (r.startsWith("!")) { out.println("  " + (Files.exists(dir().resolve("config.yaml")) ? "The model was not changed: " : "The model could not be switched: ") + r.substring(1)); return 1; }
                out.println("  The library now uses the model " + r + " at " + URL + ". The one it used before stays on the disk; researchzosho model prune removes models that are not in use.");
                return 0;
            }
            case "use" -> {
                try { return use(a.length > from + 1 ? a[from + 1] : null, a.length > from + 2 ? a[from + 2] : null, Setup.liveProbe(), out); }
                catch (IOException e) { out.println("  The settings could not be written: " + e.getMessage() + ". Nothing was changed."); return 1; }
            }
            case "prune" -> { String r = prune(a.length > from + 1 && a[from + 1].equals("--yes"), out); out.println("  " + (r.startsWith("!") ? r.substring(1) : r)); return r.startsWith("!") ? 1 : 0; }
            default -> { out.println("usage: researchzosho model install [--guard]|status|use <address> [<model>]|switch [<name>]|prune [--yes]|stop|uninstall [--force]|check|upgrade"); return 2; }
        }
    }
}
