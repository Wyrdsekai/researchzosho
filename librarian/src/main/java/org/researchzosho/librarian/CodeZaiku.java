package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.files.Layer;
import org.researchzosho.files.PlainCopies;
import org.researchzosho.mcp.McpClient;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.Outbound;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Optional single-user integration with CodeZaiku when installed on this machine: auto-detection, a persistent stdio
 * MCP bridge ({@code codezaiku mcp}) managed by {@link McpConnections}, $0 deterministic repo-map enrichment for
 * repository surveys and research runs ({@code query_repo_map}, {@code impact_of}), and keeper-approved deep codebase
 * analysis, Focus Lenses, and Clean-Room Rebuild Specifications ({@code analyze}, {@code analyze_spec}) whose outputs
 * are shelved onto the library's shelves.
 *
 * <p>Never active under multi-account hosted mode ({@link Hosted}) or when local helpers are disabled
 * ({@link Helpers#localAllowed()}). All external output returned to any model is fenced as untrusted data.
 */
public final class CodeZaiku {
    private CodeZaiku() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** Setting controlling CodeZaiku discovery: {@code auto} (unset), {@code off}, or an explicit launcher path. */
    public static final String SETTING = "RESEARCHZOSHO_CODEZAIKU";
    /** Default per-run USD spend cap setting for LLM-backed CodeZaiku runs ({@code 5} unless set; {@code off} leaves runs uncapped). */
    public static final String MAX_USD_SETTING = "RESEARCHZOSHO_CODEZAIKU_MAX_USD";
    /** Default routing profile setting for CodeZaiku runs ({@code local-only}, {@code hybrid}, {@code cost}, {@code balanced}, {@code speed}, {@code quality}). */
    public static final String OPTIMIZE_SETTING = "RESEARCHZOSHO_CODEZAIKU_OPTIMIZE";
    /** Default per-run spend cap in USD when {@link #MAX_USD_SETTING} is unset. */
    public static final double DEFAULT_MAX_USD = 5.0;
    /** Background job kind for LLM-backed CodeZaiku codebase analysis and rebuild spec runs. */
    public static final String JOB_KIND = "codezaiku-analyze";
    /** Internal connection name used when no explicit "codezaiku" MCP server entry is configured. */
    static final String BRIDGE_SERVER = "codezaiku-bridge";

    private static final Pattern DOLLAR_AMOUNT = Pattern.compile("\\$(\\d+(?:\\.\\d+)?)");
    private static final Pattern WINDOWS_DRIVE = Pattern.compile("^[A-Za-z]:.*");

    static final Set<String> ANALYZE_DEPTHS = Set.of("static", "quick", "standard", "deep");
    static final Set<String> SPEC_DEPTHS = Set.of("static", "standard");
    static final Set<String> OPTIMIZE_PROFILES = Set.of("local-only", "hybrid", "cost", "balanced", "speed", "quality");
    static final Set<String> MAP_MODES = Set.of("parts", "part", "path", "lens", "search");
    static final Set<String> PRODUCT_ACTIONS = Set.of("list", "stitch", "link", "unlink", "ignore-missing", "ignore");

    static final Duration QUICK_TIMEOUT = Duration.ofSeconds(60);
    static final Duration STATIC_TIMEOUT = Duration.ofMinutes(5);
    static final Duration DEEP_TIMEOUT = Duration.ofMinutes(60);
    static final int SURVEY_MAP_CAP = 12_000;

    /** Result of one CodeZaiku MCP tool call. */
    public record CallResult(String text, boolean error) {
        public CallResult { text = text == null ? "" : text; }
    }

    /** Result of one read-only CodeZaiku CLI invocation ({@code analyze export} or {@code ui-audit}). */
    public record CliResult(int exitCode, String stdout, String stderr) {
        public CliResult { stdout = stdout == null ? "" : stdout; stderr = stderr == null ? "" : stderr; }
    }

    /** Testable seam for invoking a CodeZaiku MCP tool. */
    @FunctionalInterface
    public interface Invoker {
        CallResult call(LibraryStore store, String tool, ObjectNode args, Duration timeout, BooleanSupplier stop) throws IOException;
    }

    /** Testable seam for invoking a read-only CodeZaiku CLI subcommand. */
    @FunctionalInterface
    public interface CliRunner {
        CliResult run(LibraryStore store, List<String> subArgs, Duration timeout, BooleanSupplier stop) throws IOException;
    }

    /** Testable seam for running a queued {@link #JOB_KIND} background job. */
    @FunctionalInterface
    public interface JobRunner {
        String run(LibraryStore store, ObjectNode job, Consumer<String> progress, BooleanSupplier stop) throws IOException;
    }

    /** Testable launcher resolver; defaults to {@link #detectLauncher()}. */
    static volatile Supplier<List<String>> LAUNCHER = CodeZaiku::detectLauncher;
    /** Testable MCP call bridge; defaults to {@link #callMcp}. */
    static volatile Invoker INVOKER = CodeZaiku::callMcp;
    /** Testable read-only CLI runner; defaults to {@link #execCli}. */
    static volatile CliRunner CLI_RUNNER = CodeZaiku::execCli;
    /** Testable background job runner; defaults to {@link #executeJob}. */
    static volatile JobRunner JOB_RUNNER = CodeZaiku::executeJob;

    // ---------------------------------------------------------------- detection

    /** Whether CodeZaiku integration is enabled and a launcher is available on this machine. */
    public static boolean available() {
        return !launcherCommand().isEmpty();
    }

    /** The resolved launcher command (typically {@code [path-to-codezaiku]}), or empty when disabled/unavailable. */
    public static List<String> launcherCommand() {
        if (Hosted.any() || !Helpers.localAllowed()) return List.of();
        String setting = Config.get(SETTING);
        if (setting != null) {
            String s = setting.strip();
            if (s.equalsIgnoreCase("off") || s.equalsIgnoreCase("none") || s.equalsIgnoreCase("false")) return List.of();
        }
        List<String> cmd = LAUNCHER.get();
        return cmd == null ? List.of() : cmd;
    }

    /** The command used to start CodeZaiku's stdio MCP server, or empty when unavailable. */
    public static List<String> mcpCommand() {
        List<String> base = launcherCommand();
        if (base.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(base);
        out.add("mcp");
        return out;
    }

    /** Default detection: setting path, CODEZAIKU_LAUNCHER, PATH, standard install directories. */
    static List<String> detectLauncher() {
        if ("off".equalsIgnoreCase(System.getProperty("researchzosho.codezaiku", ""))) return List.of();
        String setting = Config.get(SETTING);
        if (setting != null) {
            String s = setting.strip();
            if (s.equalsIgnoreCase("off") || s.equalsIgnoreCase("none") || s.equalsIgnoreCase("false")) return List.of();
            if (!s.isEmpty() && !s.equalsIgnoreCase("auto") && !s.equalsIgnoreCase("on")) {
                Path p = Path.of(s.replaceFirst("^~", System.getProperty("user.home", ".")));
                return isRunnable(p) ? List.of(p.toAbsolutePath().normalize().toString()) : List.of();
            }
        }
        String envLauncher = System.getenv("CODEZAIKU_LAUNCHER");
        if (envLauncher != null && !envLauncher.isBlank()) {
            Path p = Path.of(envLauncher.strip());
            if (isRunnable(p)) return List.of(p.toAbsolutePath().normalize().toString());
        }
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String[] names = win ? new String[]{"codezaiku.cmd", "codezaiku.bat", "codezaiku.exe", "codezaiku"} : new String[]{"codezaiku"};
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            String sep = win ? ";" : ":";
            for (String dir : pathEnv.split(sep)) {
                if (dir.isBlank()) continue;
                for (String n : names) {
                    Path candidate = Path.of(dir, n);
                    if (isRunnable(candidate)) return List.of(candidate.toAbsolutePath().normalize().toString());
                }
            }
        }
        Path home = Path.of(System.getProperty("user.home", "."));
        List<Path> standard = win
                ? List.of(home.resolve(".local/bin/codezaiku.cmd"), home.resolve(".local/bin/codezaiku.bat"))
                : List.of(home.resolve(".local/bin/codezaiku"), Path.of("/usr/local/bin/codezaiku"), Path.of("/opt/codezaiku/bin/codezaiku"));
        for (Path p : standard) if (isRunnable(p)) return List.of(p.toAbsolutePath().normalize().toString());
        return List.of();
    }

    private static boolean isRunnable(Path p) {
        try { return p != null && Files.isRegularFile(p) && Files.isExecutable(p); }
        catch (RuntimeException e) { return false; }
    }

    // ---------------------------------------------------------------- MCP bridge

    /** Default invoker: calls CodeZaiku's stdio MCP server via McpConnections (reusing an explicit "codezaiku" server if configured). */
    static CallResult callMcp(LibraryStore store, String tool, ObjectNode args, Duration timeout, BooleanSupplier stop) throws IOException {
        if (store == null) throw new IOException("No library store is open.");
        if (Hosted.on(store) || Hosted.any()) throw new IOException(Hosted.MACHINE);
        McpServers.Server s = McpServers.named(store, "codezaiku");
        if (s == null) {
            List<String> cmd = mcpCommand();
            if (cmd.isEmpty()) throw new IOException("CodeZaiku is not installed or is turned off (setting codezaiku).");
            s = new McpServers.Server();
            s.name = BRIDGE_SERVER;
            s.transport = "stdio";
            s.command = new ArrayList<>(cmd);
            s.timeoutSeconds = (int) Math.max(60, Math.min(3600, timeout.toSeconds()));
        }
        try {
            McpClient c = McpConnections.open(store, s);
            McpClient.Result r = c.call(tool, args == null ? M.createObjectNode() : args, timeout, stop);
            return new CallResult(r.text(), r.error());
        } catch (McpClient.Failure f) {
            if (f.kind == McpClient.Failure.Kind.STOPPED || f.kind == McpClient.Failure.Kind.TIMEOUT || f.kind == McpClient.Failure.Kind.GONE) {
                McpConnections.closeSoon(store, s.name);
            }
            throw new IOException(f.getMessage() + (f.said.isBlank() ? "" : ": " + Acquisitions.compress(f.said, 300)), f);
        }
    }

    /** Calls CodeZaiku via {@link #INVOKER}; rejects if unavailable or hosted. */
    static CallResult invoke(LibraryStore store, String tool, ObjectNode args, Duration timeout, BooleanSupplier stop) throws IOException {
        if (Hosted.on(store) || Hosted.any()) throw new IOException(Hosted.MACHINE);
        if (!available()) throw new IOException("CodeZaiku is not available on this computer (install codezaiku, or check the codezaiku and local_helpers settings).");
        return INVOKER.call(store, tool, args, timeout, stop);
    }

    /** Runs a read-only CodeZaiku CLI subcommand via {@link #CLI_RUNNER}; rejects if unavailable or hosted. */
    static CliResult runCli(LibraryStore store, List<String> subArgs, Duration timeout, BooleanSupplier stop) throws IOException {
        if (Hosted.on(store) || Hosted.any()) throw new IOException(Hosted.MACHINE);
        if (!available()) throw new IOException("CodeZaiku is not available on this computer (install codezaiku, or check the codezaiku and local_helpers settings).");
        return CLI_RUNNER.run(store, subArgs, timeout, stop == null ? () -> false : stop);
    }

    /** Default CLI runner: invokes {@code codezaiku <subArgs...>} directly with clean env and timeout/stop enforcement. */
    static CliResult execCli(LibraryStore store, List<String> subArgs, Duration timeout, BooleanSupplier stop) throws IOException {
        List<String> base = launcherCommand();
        if (base.isEmpty()) throw new IOException(notInstalledMessage());
        List<String> cmd = new ArrayList<>(base);
        cmd.addAll(subArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith(Config.PREFIX) || k.startsWith("CODEZAIKU_"));
        Process proc = pb.start();
        StringBuilder outBuf = new StringBuilder(), errBuf = new StringBuilder();
        Thread tOut = new Thread(() -> drainStream(proc.getInputStream(), outBuf), "cz-cli-out");
        Thread tErr = new Thread(() -> drainStream(proc.getErrorStream(), errBuf), "cz-cli-err");
        tOut.setDaemon(true); tErr.setDaemon(true);
        tOut.start(); tErr.start();
        long deadline = System.nanoTime() + Math.max(5L, timeout.toSeconds()) * 1_000_000_000L;
        try {
            while (!proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                if ((stop != null && stop.getAsBoolean()) || System.nanoTime() > deadline) {
                    proc.destroyForcibly();
                    throw new IOException(stop != null && stop.getAsBoolean() ? "CodeZaiku command stopped." : "CodeZaiku command timed out.");
                }
            }
            tOut.join(2000);
            tErr.join(2000);
            return new CliResult(proc.exitValue(), outBuf.toString(), errBuf.toString());
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("CodeZaiku command interrupted.", e);
        }
    }

    private static void drainStream(InputStream in, StringBuilder dst) {
        byte[] buf = new byte[4096];
        int cap = 4 * 1024 * 1024;
        try (in) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (dst.length() < cap) dst.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) { }
    }

    // ---------------------------------------------------------------- encrypted-layer helper

    @FunctionalInterface
    interface RepoWork<T> {
        T run(Path plainRepoDir) throws IOException;
    }

    /**
     * Hands CodeZaiku a real OS directory: a local folder outside the library is passed directly; a cloned repository
     * under an encrypted library's file layer is temporarily materialized via {@link PlainCopies}.
     */
    static <T> T withPlainRepo(Path repoDir, RepoWork<T> work) throws IOException {
        if (!Layer.wrapped(repoDir)) return work.run(repoDir.toAbsolutePath().normalize());
        try (PlainCopies plain = PlainCopies.open()) {
            Path at = plain.in(repoDir);
            return work.run(at.toAbsolutePath().normalize());
        }
    }

    // ---------------------------------------------------------------- survey enrichment ($0)

    /**
     * Enriches a repository survey with CodeZaiku's $0 deterministic static analysis map when CodeZaiku is available.
     * Never throws: returns {@code ""} when unavailable or if CodeZaiku cannot scan the repository.
     */
    static String staticMapForSurvey(LibraryStore store, Path repoDir) {
        if (store == null || repoDir == null || Hosted.on(store) || !available()) return "";
        try {
            return withPlainRepo(repoDir, plainDir -> {
                ObjectNode scanArgs = M.createObjectNode();
                scanArgs.put("project", plainDir.toString());
                scanArgs.put("depth", "static");
                CallResult scan = invoke(store, "analyze", scanArgs, STATIC_TIMEOUT, () -> false);
                if (scan.error()) return "";
                ObjectNode mapArgs = M.createObjectNode();
                mapArgs.put("project", plainDir.toString());
                mapArgs.put("mode", "parts");
                CallResult parts = invoke(store, "query_repo_map", mapArgs, QUICK_TIMEOUT, () -> false);
                String text = !parts.error() && !parts.text().isBlank() ? parts.text().strip() : scan.text().strip();
                if (text.isBlank()) return "";
                if (text.length() > SURVEY_MAP_CAP) text = text.substring(0, SURVEY_MAP_CAP) + "\n[… truncated …]";
                return text;
            });
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    // ---------------------------------------------------------------- repo target resolution

    /** A resolved repository target on disk, its short name, and its display origin. */
    record Target(Path dir, String name, String origin, boolean fromLibrary) { }

    /**
     * Resolves {@code path}, {@code url}, or {@code name} for CodeZaiku operations. Enforces single-user keeper-only
     * access and {@link OwnFolders#refuse} before touching the filesystem.
     */
    static Target resolveTarget(LibraryStore store, Patrons.Patron patron, JsonNode args) throws IOException {
        requireKeeper(store, patron);
        String pathArg = args.path("path").asText("").strip();
        String urlArg = args.path("url").asText("").strip();
        String nameArg = args.path("name").asText("").strip();
        if (!pathArg.isEmpty()) {
            rejectFlag(pathArg, "path");
            Path p = Path.of(pathArg.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize();
            OwnFolders.refuse(p, store);
            if (!Files.isDirectory(p)) throw ProtocolError.invalidArgs(p + " is not a folder.");
            return new Target(p, Repos.nameOf(p.toString()), p.toString(), false);
        }
        if (!urlArg.isEmpty()) {
            rejectFlag(urlArg, "url");
            Repos.Repo r;
            try { r = Repos.obtain(store, urlArg); }
            catch (IOException e) { throw ProtocolError.unavailable(e.getMessage()); }
            return new Target(r.dir(), r.name(), r.origin(), r.cloned());
        }
        if (!nameArg.isEmpty()) {
            rejectFlag(nameArg, "name");
            if (nameArg.contains("/") || nameArg.contains("\\") || nameArg.equals(".") || nameArg.equals("..")) {
                throw ProtocolError.invalidArgs("Give a surveyed repository's name, or pass path= or url=.");
            }
            Path cloned = store.rawDir().resolve("repos").resolve(nameArg);
            if (Files.isDirectory(cloned)) return new Target(cloned, nameArg, cloned.toString(), true);
            Finding claim = Surveys.claimFor(store, nameArg);
            if (claim != null && !claim.sources().isEmpty()) {
                String orig = claim.sources().get(0).locator();
                if (!orig.startsWith("http://") && !orig.startsWith("https://") && !orig.startsWith("git@")) {
                    Path local = Path.of(orig).toAbsolutePath().normalize();
                    OwnFolders.refuse(local, store);
                    if (Files.isDirectory(local)) return new Target(local, nameArg, orig, false);
                } else {
                    Path byOrig = store.rawDir().resolve("repos").resolve(Repos.nameOf(orig));
                    if (Files.isDirectory(byOrig)) return new Target(byOrig, nameArg, orig, true);
                }
            }
            throw ProtocolError.notFound("No repository named " + nameArg + " is in this library. Give path= or url=, or survey it first.");
        }
        throw ProtocolError.invalidArgs("Name the repository with path (a folder on this machine), url (a git address), or name (a surveyed repository).");
    }

    static void requireKeeper(LibraryStore store, Patrons.Patron patron) {
        if (Hosted.on(store) || Hosted.any()) throw ProtocolError.forbidden(Pages.t(Hosted.MACHINE));
        if (!Helpers.localAllowed()) throw ProtocolError.forbidden(Helpers.localRefusedSaid("CodeZaiku"));
        if (patron == null || (!patron.person() && !(patron.web() && !WebAccess.signInRequired()))) {
            throw ProtocolError.forbidden("Only the person who keeps this library can run CodeZaiku on this computer.");
        }
        if (Patrons.KEY_READ.equals(patron.runtime())) {
            throw ProtocolError.forbidden("This key reads only.");
        }
    }

    static void rejectFlag(String v, String field) {
        if (v != null && v.strip().startsWith("-")) throw ProtocolError.invalidArgs(field + " cannot start with '-'.");
    }

    /** Validation for {@link #MAX_USD_SETTING} in {@link Settings#refuse}: positive USD amount, or {@code off}. */
    static String refuseMaxUsd(String shortName, String value) {
        if (value == null || value.isBlank()) return "";
        String v = value.strip();
        if (v.equalsIgnoreCase("off") || v.equalsIgnoreCase("none")) return "";
        try {
            double d = Double.parseDouble(v);
            if (Double.isFinite(d) && d > 0.0) return "";
        } catch (NumberFormatException ignored) { }
        return shortName + " is a positive dollar cap (for example 5 or 2.50), or off.";
    }

    /** Configured default spend cap in USD ({@link #DEFAULT_MAX_USD} when unset; {@code null} when explicitly {@code off}). */
    static Double configuredMaxUsd() {
        String raw = Config.get(MAX_USD_SETTING);
        if (raw == null || raw.isBlank()) return DEFAULT_MAX_USD;
        String v = raw.strip();
        if (v.equalsIgnoreCase("off") || v.equalsIgnoreCase("none")) return null;
        try {
            double d = Double.parseDouble(v);
            return Double.isFinite(d) && d > 0.0 ? d : DEFAULT_MAX_USD;
        } catch (NumberFormatException ignored) {
            return DEFAULT_MAX_USD;
        }
    }

    /** Effective spend cap for a call: explicit {@code max_usd} overrides {@link #configuredMaxUsd()}. */
    static Double resolveMaxUsd(JsonNode args) {
        if (args != null && args.hasNonNull("max_usd") && !args.path("max_usd").asText("").isBlank()) {
            double v = args.path("max_usd").isNumber() ? args.path("max_usd").asDouble() : parsePositive(args.path("max_usd").asText(), "max_usd");
            if (!Double.isFinite(v) || v <= 0.0) throw ProtocolError.invalidArgs("max_usd must be a positive number.");
            return v;
        }
        return configuredMaxUsd();
    }

    /** Effective routing profile: explicit {@code optimize} overrides {@link #OPTIMIZE_SETTING}. */
    static String resolveOptimize(JsonNode args) {
        String given = args == null ? "" : args.path("optimize").asText("").strip().toLowerCase(Locale.ROOT);
        if (!given.isEmpty()) {
            if (!OPTIMIZE_PROFILES.contains(given)) throw ProtocolError.invalidArgs("optimize must be local-only, hybrid, cost, balanced, speed or quality.");
            return given;
        }
        String cfg = Config.get(OPTIMIZE_SETTING);
        if (cfg != null) {
            String c = cfg.strip().toLowerCase(Locale.ROOT);
            if (OPTIMIZE_PROFILES.contains(c)) return c;
        }
        return "";
    }

    /** Normalizes and validates an optional relative subdirectory inside a repository. */
    static String normalizeSubpath(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip().replace('\\', '/');
        rejectFlag(s, "subpath");
        while (s.startsWith("./")) s = s.substring(2);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty() || s.equals(".")) return "";
        if (s.startsWith("/") || s.startsWith("~") || WINDOWS_DRIVE.matcher(s).matches()) {
            throw ProtocolError.invalidArgs("subpath must be a relative folder inside the repository.");
        }
        Path norm = Path.of(s).normalize();
        String out = norm.toString().replace('\\', '/');
        if (out.equals("..") || out.startsWith("../") || out.equals(".")) {
            throw ProtocolError.invalidArgs("subpath cannot leave the repository.");
        }
        return out;
    }

    /** Resolves and validates {@code subpath} under {@code repoRoot} without escaping the repository. */
    static Path scopedDir(LibraryStore store, Path repoRoot, String subpath) {
        Path base = repoRoot.toAbsolutePath().normalize();
        if (subpath == null || subpath.isEmpty()) return base;
        Path sub = base.resolve(subpath).normalize();
        if (!sub.startsWith(base)) throw ProtocolError.invalidArgs("subpath cannot leave the repository.");
        OwnFolders.refuse(sub, store);
        if (!Files.isDirectory(sub)) throw ProtocolError.invalidArgs("subpath is not a folder inside the repository: " + subpath);
        return sub;
    }

    /** Reads and validates optional {@code excludes} path/glob patterns for {@code analyze}. */
    static List<String> resolveExcludes(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || node.isNull() || node.isMissingNode()) return out;
        if (node.isTextual()) {
            String s = node.asText("").strip();
            if (!s.isEmpty()) { rejectFlag(s, "excludes"); out.add(s); }
            return out;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                String s = item.asText("").strip();
                if (s.isEmpty()) continue;
                rejectFlag(s, "excludes");
                out.add(s);
            }
        }
        return out;
    }

    static boolean needsLlm(String op, JsonNode args) {
        String depth = args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
        if ("spec".equals(op)) return !"static".equals(depth);
        String focus = args.path("focus").asText("").strip();
        return !"static".equals(depth) || !focus.isEmpty();
    }

    // ---------------------------------------------------------------- protocol ops: map, impact, analyze, spec

    /** {@code library_repo} / {@code library_survey} {@code op=map}: $0 instant architectural map query. */
    static ObjectNode mapOp(LibraryStore store, Patrons.Patron patron, JsonNode args, ObjectNode r) throws IOException {
        Target target = resolveTarget(store, patron, args);
        if (!available()) throw ProtocolError.unavailable(notInstalledMessage());
        String mode = args.path("mode").asText("parts").strip().toLowerCase(Locale.ROOT);
        if (!MAP_MODES.contains(mode)) throw ProtocolError.invalidArgs("mode must be parts, part, path, lens or search.");
        String query = args.path("query").asText("").strip();
        String from = args.path("from").asText("").strip();
        String to = args.path("to").asText("").strip();
        int limit = Math.max(1, Math.min(50, args.path("limit").asInt(8)));
        if (mode.equals("path") && (from.isEmpty() || to.isEmpty())) throw ProtocolError.invalidArgs("mode=path needs from and to (module names).");
        if (mode.equals("search") && query.isEmpty()) throw ProtocolError.invalidArgs("mode=search needs query.");

        String subpath = normalizeSubpath(args.path("subpath").asText(""));
        scopedDir(store, target.dir(), subpath);
        String text = withPlainRepo(target.dir(), plainDir -> queryMapWithBootstrap(store, subpath.isEmpty() ? plainDir : plainDir.resolve(subpath).normalize(), mode, query, from, to, limit, () -> false));
        r.put("op", "map").put("name", target.name()).put("origin", target.origin()).put("mode", mode);
        if (!subpath.isEmpty()) r.put("subpath", subpath);
        r.put("text", text);
        r.put("summary", "Architectural map (" + mode + ") for " + target.name() + (subpath.isEmpty() ? "" : "/" + subpath) + " from CodeZaiku ($0, read-only).");
        return r;
    }

    /** {@code library_repo} / {@code library_survey} {@code op=impact}: $0 instant blast-radius and coupling check. */
    static ObjectNode impactOp(LibraryStore store, Patrons.Patron patron, JsonNode args, ObjectNode r) throws IOException {
        Target target = resolveTarget(store, patron, args);
        if (!available()) throw ProtocolError.unavailable(notInstalledMessage());
        String what = args.path("target").asText(args.path("file").asText("")).strip();
        if (what.isEmpty()) throw ProtocolError.invalidArgs("Give target (a relative file path or component name inside " + target.name() + ").");
        rejectFlag(what, "target");
        String subpath = normalizeSubpath(args.path("subpath").asText(""));
        scopedDir(store, target.dir(), subpath);

        String text = withPlainRepo(target.dir(), plainDir -> impactWithBootstrap(store, subpath.isEmpty() ? plainDir : plainDir.resolve(subpath).normalize(), what, () -> false));
        r.put("op", "impact").put("name", target.name()).put("origin", target.origin()).put("target", what);
        if (!subpath.isEmpty()) r.put("subpath", subpath);
        r.put("text", text);
        r.put("summary", "Impact and coupling check for " + what + " in " + target.name() + (subpath.isEmpty() ? "" : "/" + subpath) + " from CodeZaiku ($0, read-only).");
        return r;
    }

    static String queryMapWithBootstrap(LibraryStore store, Path plainDir, String mode, String query, String from, String to, int limit, BooleanSupplier stop) throws IOException {
        ObjectNode a = M.createObjectNode();
        a.put("project", plainDir.toString()).put("mode", mode).put("limit", limit);
        if (!query.isEmpty()) a.put("query", query);
        if (!from.isEmpty()) a.put("from", from);
        if (!to.isEmpty()) a.put("to", to);
        CallResult res = invoke(store, "query_repo_map", a, QUICK_TIMEOUT, stop);
        if (res.error() && looksLikeNoSavedMap(res.text())) {
            ObjectNode scan = M.createObjectNode().put("project", plainDir.toString()).put("depth", "static");
            CallResult scanned = invoke(store, "analyze", scan, STATIC_TIMEOUT, stop);
            if (!scanned.error()) res = invoke(store, "query_repo_map", a, QUICK_TIMEOUT, stop);
        }
        if (res.error()) throw ProtocolError.unavailable("CodeZaiku query_repo_map failed: " + res.text().strip());
        return res.text().strip();
    }

    static String impactWithBootstrap(LibraryStore store, Path plainDir, String target, BooleanSupplier stop) throws IOException {
        ObjectNode a = M.createObjectNode().put("project", plainDir.toString()).put("target", target);
        CallResult res = invoke(store, "impact_of", a, QUICK_TIMEOUT, stop);
        if (res.error() && looksLikeNoSavedMap(res.text())) {
            ObjectNode scan = M.createObjectNode().put("project", plainDir.toString()).put("depth", "static");
            CallResult scanned = invoke(store, "analyze", scan, STATIC_TIMEOUT, stop);
            if (!scanned.error()) res = invoke(store, "impact_of", a, QUICK_TIMEOUT, stop);
        }
        if (res.error()) throw ProtocolError.unavailable("CodeZaiku impact_of failed: " + res.text().strip());
        return res.text().strip();
    }

    private static boolean looksLikeNoSavedMap(String text) {
        String s = text == null ? "" : text.toLowerCase(Locale.ROOT);
        return s.contains("no saved") || s.contains("no analysis") || s.contains("run `codezaiku analyze`") || s.contains("not been analyzed") || s.contains("no map");
    }

    /**
     * {@code library_repo} / {@code library_survey} {@code op=analyze} or {@code op=spec}:
     * <ul>
     *   <li>{@code preflight_only=true} or LLM-backed without {@code approve_spend=true}: runs CodeZaiku's $0 preflight and returns the estimate with {@code needs_approval: true}.</li>
     *   <li>$0 static ({@code depth=static} with no {@code focus}): runs synchronously, shelves the markdown briefing/spec onto the library's shelves, writes a draft claim, and returns it.</li>
     *   <li>Approved LLM-backed ({@code approve_spend=true}): files a tracked background {@link #JOB_KIND} job and returns its {@code job_id}.</li>
     * </ul>
     */
    static ObjectNode analyzeOrSpecOp(LibraryStore store, Patrons.Patron patron, String op, JsonNode args, ObjectNode r) throws IOException {
        Target target = resolveTarget(store, patron, args);
        if (!available()) throw ProtocolError.unavailable(notInstalledMessage());
        boolean isSpec = "spec".equals(op);
        String depth = args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
        if (isSpec && !SPEC_DEPTHS.contains(depth)) throw ProtocolError.invalidArgs("For spec, depth must be static or standard.");
        if (!isSpec && !ANALYZE_DEPTHS.contains(depth)) throw ProtocolError.invalidArgs("depth must be static, quick, standard or deep.");
        String optimize = resolveOptimize(args);
        String subpath = normalizeSubpath(args.path("subpath").asText(""));
        scopedDir(store, target.dir(), subpath);
        List<String> excludes = resolveExcludes(args.path("excludes"));
        String focus = args.path("focus").asText("").strip();
        String lensName = args.path("lens_name").asText("").strip();
        String fromLens = args.path("from_lens").asText("").strip();
        String targetStack = args.path("target_stack").asText("").strip();
        String scope = args.path("scope").asText("").strip();
        String model = args.path("model").asText("").strip();
        String fastModel = args.path("fast_model").asText("").strip();
        String outDirArg = isSpec ? args.path("out_dir").asText("").strip() : "";
        Path specOutDir = outDirArg.isEmpty() ? null : resolveSpecOutDir(store, outDirArg);
        for (String[] pair : new String[][]{{"focus", focus}, {"lens_name", lensName}, {"from_lens", fromLens}, {"target_stack", targetStack}, {"scope", scope}, {"model", model}, {"fast_model", fastModel}}) {
            rejectFlag(pair[1], pair[0]);
        }
        Double maxUsd = resolveMaxUsd(args);
        List<String> extraPaths = resolveExtraPaths(store, args.path("extra_paths"));

        boolean llm = needsLlm(op, args);
        boolean preflightOnly = args.path("preflight_only").asBoolean(false);
        boolean approveSpend = args.path("approve_spend").asBoolean(false);

        ObjectNode effectiveArgs = args.isObject() ? ((ObjectNode) args).deepCopy() : M.createObjectNode();
        if (!optimize.isEmpty()) effectiveArgs.put("optimize", optimize);
        if (!subpath.isEmpty()) effectiveArgs.put("subpath", subpath);
        if (!excludes.isEmpty()) { ArrayNode ex = effectiveArgs.putArray("excludes"); excludes.forEach(ex::add); }
        if (maxUsd != null) effectiveArgs.put("max_usd", maxUsd);
        if (specOutDir != null) effectiveArgs.put("out_dir", specOutDir.toString());

        r.put("op", op).put("name", target.name()).put("origin", target.origin()).put("depth", depth);
        if (!subpath.isEmpty()) r.put("subpath", subpath);
        if (!optimize.isEmpty()) r.put("optimize", optimize);
        if (!focus.isEmpty()) r.put("focus", focus);
        if (!targetStack.isEmpty()) r.put("target_stack", targetStack);
        if (llm) {
            if (maxUsd != null) r.put("max_usd", maxUsd);
            else r.put("uncapped", true);
        }

        if (preflightOnly || (llm && !approveSpend)) {
            String preflight = runPreflight(store, op, target.dir(), subpath, extraPaths, effectiveArgs);
            Double estHigh = llm ? parseEstimatedHighUsd(preflight) : null;
            boolean exceeds = llm && maxUsd != null && estHigh != null && estHigh > maxUsd + 1e-6;
            String notice = llm ? capNotice(maxUsd, estHigh, optimize) : "";
            r.put("preflight_only", preflightOnly);
            r.put("needs_approval", llm && !approveSpend);
            r.put("preflight", preflight);
            if (estHigh != null) r.put("estimated_high_usd", estHigh);
            if (llm) {
                r.put("exceeds_max_usd", exceeds);
                r.put("cap_notice", notice);
            }
            String targetLabel = target.name() + (subpath.isEmpty() ? "" : "/" + subpath);
            r.put("summary", llm && !approveSpend
                    ? "Preflight estimate for CodeZaiku " + (isSpec ? "rebuild spec" : "analysis") + " of " + targetLabel
                      + " ($0 spent so far). " + notice + " Review the estimate and re-run with approve_spend=true to start the background run."
                    : "Preflight estimate for " + targetLabel + " ($0 spent)." + (notice.isEmpty() ? "" : " " + notice));
            r.put("next", llm && !approveSpend ? "Re-call with approve_spend=true (and optional max_usd, subpath, excludes or optimize=local-only|hybrid) to run in the background and shelve the result." : "");
            return r;
        }

        // $0 deterministic static analysis / static rebuild spec: run directly and shelve immediately
        if (!llm && !args.path("async").asBoolean(false)) {
            Shelved shelved = runAndShelve(store, op, target, extraPaths, effectiveArgs, patron.writer(), p -> { }, () -> false);
            r.put("raw", shelved.raw());
            r.put("locator", shelved.locator());
            r.put("claim_id", shelved.claimId());
            if (!shelved.htmlExport().isEmpty()) { r.put("html_export", shelved.htmlExport()); r.put("html_url", shelved.htmlUrl()); }
            if (!shelved.specBundle().isEmpty()) { r.put("spec_bundle", shelved.specBundle()); r.put("spec_bundle_url", shelved.specBundleUrl()); }
            if (!shelved.specOutDir().isEmpty()) r.put("spec_out_dir", shelved.specOutDir());
            if (shelved.milestonesCount() > 0) r.put("milestones_count", shelved.milestonesCount());
            if (!shelved.buildCommand().isEmpty()) r.put("build_command", shelved.buildCommand());
            if (!shelved.cost().isEmpty()) r.put("cost", shelved.cost());
            r.put("text", shelved.preview());
            r.put("summary", shelved.summary());
            r.put("next", isSpec && !shelved.buildCommand().isEmpty()
                    ? "To execute this clean-room rebuild in CodeZaiku: " + shelved.buildCommand()
                    : (!shelved.htmlUrl().isEmpty() ? "Open " + shelved.htmlUrl() + " for the interactive HTML Explorer; " : "")
                      + "library_get opens the shelved artifact or draft claim; op=map and op=impact query the saved architectural map at $0.");
            return r;
        }

        // Approved LLM-backed (or explicitly async) run: file as a tracked background job
        ObjectNode jobArgs = M.createObjectNode();
        jobArgs.put("op", op);
        jobArgs.put("name", target.name());
        jobArgs.put("origin", target.origin());
        jobArgs.put("repo_dir", target.dir().toString());
        if (!subpath.isEmpty()) jobArgs.put("subpath", subpath);
        jobArgs.put("depth", depth);
        if (!optimize.isEmpty()) jobArgs.put("optimize", optimize);
        if (!focus.isEmpty()) jobArgs.put("focus", focus);
        if (!lensName.isEmpty()) jobArgs.put("lens_name", lensName);
        if (!fromLens.isEmpty()) jobArgs.put("from_lens", fromLens);
        if (!targetStack.isEmpty()) jobArgs.put("target_stack", targetStack);
        if (!scope.isEmpty()) jobArgs.put("scope", scope);
        if (!model.isEmpty()) jobArgs.put("model", model);
        if (!fastModel.isEmpty()) jobArgs.put("fast_model", fastModel);
        if (maxUsd != null) jobArgs.put("max_usd", maxUsd);
        if (specOutDir != null) jobArgs.put("out_dir", specOutDir.toString());
        if (!excludes.isEmpty()) { ArrayNode ex = jobArgs.putArray("excludes"); excludes.forEach(ex::add); }
        if (args.has("fix_findings")) jobArgs.put("fix_findings", args.path("fix_findings").asBoolean(true));
        if (args.path("catch_up").asBoolean(false)) jobArgs.put("catch_up", true);
        if (args.path("fresh").asBoolean(false)) jobArgs.put("fresh", true);
        if (!extraPaths.isEmpty()) { ArrayNode ex = jobArgs.putArray("extra_paths"); extraPaths.forEach(ex::add); }
        jobArgs.put("writer", patron.writer());

        Jobs jobs = new Jobs(store, j -> "");
        String jid = jobs.submit(JOB_KIND, patron.did(), jobArgs);
        r.put("job_id", jid);
        r.put("kind", JOB_KIND);
        r.put("state", "queued");
        String label = describeWork(op, target.name(), subpath, depth, focus, targetStack);
        String capTag = maxUsd != null ? String.format(Locale.ROOT, " (spend cap $%.2f)", maxUsd) : " (no spend cap)";
        r.put("summary", "Started " + jid + " to run " + label + capTag + " via CodeZaiku and shelve the result.");
        r.put("next", "library_job with job_id=\"" + jid + "\" follows progress; when done, the output is on the shelves under collection repos.");
        store.circulate("codezaiku", patron.label(), jid + " " + op + " " + target.name() + (subpath.isEmpty() ? "" : "/" + subpath) + " depth=" + depth
                + (focus.isEmpty() ? "" : " focus=" + focus) + (maxUsd != null ? String.format(Locale.ROOT, " cap=$%.2f", maxUsd) : " cap=off"));
        return r;
    }

    private static List<String> resolveExtraPaths(LibraryStore store, JsonNode node) throws IOException {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) return out;
        for (JsonNode item : node) {
            String s = item.asText("").strip();
            if (s.isEmpty()) continue;
            rejectFlag(s, "extra_paths");
            if (Repos.isUrl(s)) {
                Repos.Repo cloned = Repos.obtain(store, s);
                out.add(cloned.dir().toString());
            } else {
                Path p = Path.of(s.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize();
                OwnFolders.refuse(p, store);
                if (!Files.isDirectory(p)) throw ProtocolError.invalidArgs("extra_paths entry is not a folder: " + p);
                out.add(p.toString());
            }
        }
        return out;
    }

    private static double parsePositive(String raw, String field) {
        try { return Double.parseDouble(raw.strip()); }
        catch (NumberFormatException e) { throw ProtocolError.invalidArgs(field + " must be a positive number."); }
    }

    /** Runs CZ's $0 preflight estimate for {@code op=analyze} or {@code op=spec}. */
    static String runPreflight(LibraryStore store, String op, Path repoDir, String subpath, List<String> extraPaths, JsonNode args) throws IOException {
        return withPlainRepo(repoDir, plainDir -> {
            Path scoped = subpath == null || subpath.isEmpty() ? plainDir : plainDir.resolve(subpath).normalize();
            ObjectNode czArgs = buildCzArgs(op, scoped, extraPaths, args, null, true, false);
            CallResult res = invoke(store, "spec".equals(op) ? "analyze_spec" : "analyze", czArgs, STATIC_TIMEOUT, () -> false);
            if (res.error()) {
                String msg = res.text().isBlank() ? "CodeZaiku preflight failed with no message." : "CodeZaiku preflight failed: " + Acquisitions.compress(res.text().strip(), 300);
                throw ProtocolError.unavailable(msg);
            }
            return res.text().strip();
        });
    }

    /** Result of preflighting an LLM-backed chat call before offering a yes/no confirmation prompt. */
    record ChatPreflight(boolean ok, String summary, String capNotice, String error, Double maxUsd, String optimize, boolean exceedsCap) { }

    /**
     * Runs CodeZaiku's $0 preflight before chat offers a yes/no prompt for an LLM-backed {@code analyze} or
     * {@code spec}. Never swallows failures silently: when preflight fails, chat refuses to ask for a blind yes.
     */
    static ChatPreflight preflightForChat(LibraryStore store, Patrons.Patron patron, JsonNode args) {
        String op = args.path("op").asText("analyze").strip().toLowerCase(Locale.ROOT);
        try {
            Target t = resolveTarget(store, patron, args);
            if (!available()) return new ChatPreflight(false, "", "", notInstalledMessage(), null, "", false);
            String subpath = normalizeSubpath(args.path("subpath").asText(""));
            scopedDir(store, t.dir(), subpath);
            List<String> extras = resolveExtraPaths(store, args.path("extra_paths"));
            List<String> excludes = resolveExcludes(args.path("excludes"));
            Double maxUsd = resolveMaxUsd(args);
            String optimize = resolveOptimize(args);
            ObjectNode effective = args.isObject() ? ((ObjectNode) args).deepCopy() : M.createObjectNode();
            if (maxUsd != null) effective.put("max_usd", maxUsd);
            if (!optimize.isEmpty()) effective.put("optimize", optimize);
            if (!excludes.isEmpty()) { ArrayNode ex = effective.putArray("excludes"); excludes.forEach(ex::add); }
            String pre = runPreflight(store, op, t.dir(), subpath, extras, effective);
            if (pre.isBlank()) return new ChatPreflight(false, "", "", "CodeZaiku returned an empty preflight estimate.", maxUsd, optimize, false);
            String gist = preflightSummaryLine(pre);
            Double estHigh = parseEstimatedHighUsd(pre);
            boolean exceeds = maxUsd != null && estHigh != null && estHigh > maxUsd + 1e-6;
            String notice = capNotice(maxUsd, estHigh, optimize);
            return new ChatPreflight(true, gist, notice, "", maxUsd, optimize, exceeds);
        } catch (IOException | RuntimeException e) {
            return new ChatPreflight(false, "", "", e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage(), null, "", false);
        }
    }

    /**
     * Plain-English confirmation phrase for chat ({@link Librarian#actPhrase}): describes the work cleanly. When called
     * directly without a precomputed {@link ChatPreflight}, appends a best-effort cap note; {@link Librarian#held}
     * uses {@link #preflightForChat} so LLM-backed runs never ask for a blind yes.
     */
    static String confirmPhrase(LibraryStore store, JsonNode args) {
        String op = args.path("op").asText("analyze").strip().toLowerCase(Locale.ROOT);
        if ("products".equals(op)) {
            String action = args.path("action").asText("list").strip().toLowerCase(Locale.ROOT);
            String label = args.path("product_name").asText(args.path("target").asText("")).strip();
            return "run CodeZaiku cross-repo products (" + action + (label.isEmpty() ? "" : ": " + label) + ") at $0";
        }
        if ("ui_audit".equals(op)) {
            String target = args.path("url").asText(args.path("path").asText("the page")).strip();
            return "run CodeZaiku's $0 headless Chromium UI audit on " + target + " and keep the report and screenshots";
        }
        String name = args.path("name").asText(args.path("path").asText(args.path("url").asText("the repository"))).strip();
        String subpath = "";
        try { subpath = normalizeSubpath(args.path("subpath").asText("")); } catch (RuntimeException ignored) { }
        String depth = args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
        String focus = args.path("focus").asText("").strip();
        String targetStack = args.path("target_stack").asText("").strip();
        return "run " + describeWork(op, name, subpath, depth, focus, targetStack) + " with CodeZaiku and shelve the result";
    }

    /** Extracts the highest estimated dollar figure from CodeZaiku's preflight text, ignoring any {@code Cap: $X} figure. */
    static Double parseEstimatedHighUsd(String preflight) {
        if (preflight == null || preflight.isBlank()) return null;
        Double est = maxDollarOnLines(preflight, true);
        if (est != null) return est;
        return maxDollarOnLines(preflight, false);
    }

    private static Double maxDollarOnLines(String text, boolean strictCostLine) {
        Double best = null;
        for (String line : text.split("\\R")) {
            String l = line.strip();
            if (l.isEmpty()) continue;
            String low = l.toLowerCase(Locale.ROOT);
            if (low.startsWith("cap:") || low.contains("$0 ready") || low.contains("$0 spent")) continue;
            if (strictCostLine && !(low.contains("est") && low.contains("cost")) && !(low.contains("estimated") && l.contains("$"))) continue;
            if (!strictCostLine && !l.contains("$")) continue;
            String withoutCap = l.replaceFirst("(?i)\\bcap\\s*:.*$", "");
            Matcher m = DOLLAR_AMOUNT.matcher(withoutCap);
            while (m.find()) {
                try {
                    double v = Double.parseDouble(m.group(1));
                    if (Double.isFinite(v) && (best == null || v > best)) best = v;
                } catch (NumberFormatException ignored) { }
            }
        }
        return best;
    }

    /** Always-shown spend cap and cost-control notice for LLM-backed CodeZaiku runs. */
    static String capNotice(Double maxUsd, Double estimatedHighUsd, String optimize) {
        String optNote = "local-only".equals(optimize) ? " Routing: local-only ($0 local models)."
                : optimize != null && !optimize.isEmpty() ? " Routing: " + optimize + "." : "";
        if (maxUsd == null) {
            return "WARNING: No spend cap is set (codezaiku_max_usd=off)." + optNote
                    + " Pass max_usd (or set codezaiku_max_usd) on large repos, or narrow with subpath/excludes or optimize=local-only ($0).";
        }
        String capFmt = String.format(Locale.ROOT, "$%.2f", maxUsd);
        if (estimatedHighUsd != null && estimatedHighUsd > maxUsd + 1e-6) {
            return String.format(Locale.ROOT,
                    "WARNING: Estimated cost (up to $%.2f) exceeds your %s spend cap (codezaiku_max_usd) — CodeZaiku stops at the cap.%s Narrow with subpath/excludes, use optimize=local-only ($0) or hybrid, try depth=quick, or raise max_usd.",
                    estimatedHighUsd, capFmt, optNote);
        }
        return "Spend cap: " + capFmt + " (codezaiku_max_usd; change via max_usd or settings)." + optNote
                + " To spend less on large repos: narrow with subpath/excludes, use optimize=local-only ($0) or hybrid, or depth=static ($0).";
    }

    static String preflightSummaryLine(String preflight) {
        if (preflight == null || preflight.isBlank()) return "";
        List<String> kept = new ArrayList<>();
        for (String line : preflight.split("\\R")) {
            String l = line.strip();
            if (l.isEmpty() || l.startsWith("Approval required")) continue;
            String low = l.toLowerCase(Locale.ROOT);
            if (low.startsWith("preflight:") || low.startsWith("depth:") || low.startsWith("deep seat:") || low.startsWith("fast seat:")
                    || low.startsWith("est. cost:") || l.contains("$") || low.contains("cost") || low.contains("file") || low.contains("shard")) {
                kept.add(l.replaceAll("\\s{2,}", " "));
                if (kept.size() >= 4) break;
            }
        }
        if (kept.isEmpty()) {
            String first = ModelsTurn.firstLine(preflight);
            return first.isEmpty() ? "" : Acquisitions.compress(first, 180);
        }
        return Acquisitions.compress(String.join("; ", kept), 360);
    }

    static String describeWork(String op, String name, String depth, String focus, String targetStack) {
        return describeWork(op, name, "", depth, focus, targetStack);
    }

    static String describeWork(String op, String name, String subpath, String depth, String focus, String targetStack) {
        String target = subpath == null || subpath.isEmpty() ? name : name + "/" + subpath;
        if ("spec".equals(op)) {
            return "a CodeZaiku " + depth + " clean-room rebuild spec for " + target + (targetStack.isEmpty() ? "" : " (target: " + targetStack + ")");
        }
        String kind = focus.isEmpty() ? depth + " codebase analysis" : "a \"" + focus + "\" focus lens (" + depth + ")";
        return "CodeZaiku " + kind + " of " + target;
    }

    static ObjectNode buildCzArgs(String op, Path plainDir, List<String> extraPaths, JsonNode args, Path outFile, boolean preflightOnly, boolean approveSpend) {
        ObjectNode a = M.createObjectNode();
        a.put("project", plainDir.toString());
        if (extraPaths != null && !extraPaths.isEmpty()) {
            ArrayNode ex = a.putArray("extraProjects");
            extraPaths.forEach(ex::add);
        }
        String depth = args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
        a.put("depth", depth);
        String optimize = args.path("optimize").asText("").strip();
        if (!optimize.isEmpty()) a.put("optimize", optimize);
        String model = args.path("model").asText("").strip();
        if (!model.isEmpty()) a.put("model", model);
        if (args.hasNonNull("max_usd") && args.path("max_usd").isNumber()) a.put("maxUsd", args.path("max_usd").asDouble());
        if ("spec".equals(op)) {
            String ts = args.path("target_stack").asText("").strip();
            if (!ts.isEmpty()) a.put("targetStack", ts);
            String sc = args.path("scope").asText("").strip();
            if (!sc.isEmpty()) a.put("scope", sc);
            if (args.has("fix_findings")) a.put("fixFindings", args.path("fix_findings").asBoolean(true));
            if (outFile != null) { a.put("out", outFile.toString()); a.put("format", "md"); }
        } else {
            String fast = args.path("fast_model").asText("").strip();
            if (!fast.isEmpty()) a.put("fastModel", fast);
            String focus = args.path("focus").asText("").strip();
            if (!focus.isEmpty()) a.put("focus", focus);
            String ln = args.path("lens_name").asText("").strip();
            if (!ln.isEmpty()) a.put("lensName", ln);
            String fl = args.path("from_lens").asText("").strip();
            if (!fl.isEmpty()) a.put("fromLens", fl);
            List<String> excludes = resolveExcludes(args.path("excludes"));
            if (!excludes.isEmpty()) { ArrayNode ex = a.putArray("excludes"); excludes.forEach(ex::add); }
            if (args.path("catch_up").asBoolean(false)) a.put("catchUp", true);
            if (args.path("fresh").asBoolean(false)) a.put("fresh", true);
            if (outFile != null) { a.put("out", outFile.toString()); a.put("format", "md"); }
        }
        if (preflightOnly) a.put("preflightOnly", true);
        if (approveSpend) a.put("approveSpend", true);
        return a;
    }

    // ---------------------------------------------------------------- background job execution & shelving

    /** Entry point called by {@link LibrarianDaemon} for a {@link #JOB_KIND} job. */
    public static String runJob(LibraryStore store, ObjectNode job, Consumer<String> progress, BooleanSupplier stop) throws IOException {
        return JOB_RUNNER.run(store, job, progress == null ? s -> { } : progress, stop == null ? () -> false : stop);
    }

    static String executeJob(LibraryStore store, ObjectNode job, Consumer<String> progress, BooleanSupplier stop) throws IOException {
        if (Hosted.on(store) || Hosted.any()) throw new Jobs.Failure(Hosted.MACHINE);
        if (!available()) throw new Jobs.Failure(notInstalledMessage());
        JsonNode a = job.path("args");
        String op = a.path("op").asText("analyze");
        String name = a.path("name").asText("repo");
        String origin = a.path("origin").asText(name);
        Path repoDir = Path.of(a.path("repo_dir").asText(""));
        if (!Files.isDirectory(repoDir)) throw new Jobs.Failure("Repository folder is no longer available: " + repoDir);
        List<String> extras = new ArrayList<>();
        for (JsonNode ex : a.path("extra_paths")) if (!ex.asText("").isBlank()) extras.add(ex.asText());
        String writer = a.path("writer").asText("person");
        Shelved shelved = runAndShelve(store, op, new Target(repoDir, name, origin, false), extras, a, writer, progress, stop);
        return shelved.summary();
    }

    record Shelved(String locator, String raw, String claimId, String preview, String cost,
                   String htmlExport, String htmlUrl, String specBundle, String specBundleUrl,
                   String specOutDir, int milestonesCount, String buildCommand, String summary) { }

    static Shelved runAndShelve(LibraryStore store, String op, Target target, List<String> extraPaths, JsonNode args, String writer,
                                Consumer<String> progress, BooleanSupplier stop) throws IOException {
        boolean isSpec = "spec".equals(op);
        String subpath = normalizeSubpath(args.path("subpath").asText(""));
        if (!subpath.isEmpty()) scopedDir(store, target.dir(), subpath);
        String depth = args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
        String focus = args.path("focus").asText("").strip();
        String targetStack = args.path("target_stack").asText("").strip();
        String outDirArg = isSpec ? args.path("out_dir").asText("").strip() : "";
        Path specOutTarget = outDirArg.isEmpty() ? null : resolveSpecOutDir(store, outDirArg);
        boolean llm = needsLlm(op, args);
        progress.accept("Running " + describeWork(op, target.name(), subpath, depth, focus, targetStack) + "…");

        Path outDir = Files.createTempDirectory("rz-codezaiku-");
        Path outFile = outDir.resolve(isSpec ? "REBUILD_SPEC.md" : "BRIEFING.md");
        Path outHtml = outDir.resolve("BRIEFING.html");
        String[] mcpCombined = new String[]{""};
        byte[][] htmlBytesBox = new byte[][]{null};
        try {
            String rawText = withPlainRepo(target.dir(), plainDir -> {
                Path scoped = subpath.isEmpty() ? plainDir : plainDir.resolve(subpath).normalize();
                ObjectNode czArgs = buildCzArgs(op, scoped, extraPaths, args, isSpec ? outDir : outFile, false, llm);
                Duration timeout = llm ? DEEP_TIMEOUT : STATIC_TIMEOUT;
                CallResult res = invoke(store, isSpec ? "analyze_spec" : "analyze", czArgs, timeout, stop);
                mcpCombined[0] = res.text().strip();
                if (res.error()) throw new Jobs.Failure("CodeZaiku " + (isSpec ? "analyze_spec" : "analyze") + " failed: " + Acquisitions.compress(res.text().strip(), 600));
                // Best-effort $0 standalone HTML Explorer export from CZ's freshly saved snapshot
                if (!isSpec) {
                    htmlBytesBox[0] = tryExportHtml(store, scoped, outHtml, stop);
                }
                String fileText = readOutputFiles(outDir, outFile);
                return !fileText.isBlank() ? fileText : res.text().strip();
            });
            if (rawText.isBlank()) throw new Jobs.Failure("CodeZaiku returned no analysis text for " + target.name() + ".");

            progress.accept("Shelving CodeZaiku output into the library…");
            String actualCost = extractActualCostLine(mcpCombined[0], rawText);
            String slug = slugOf(op, subpath, depth, focus, targetStack);
            String hash = Conversations.hash8(rawText);
            String locator = "codezaiku://" + op + "/" + target.name() + "/" + slug + "-" + hash;
            String displayName = subpath.isEmpty() ? target.name() : target.name() + "/" + subpath;
            String docTitle = isSpec
                    ? "Rebuild specification: " + displayName + (targetStack.isEmpty() ? "" : " (" + targetStack + ")")
                    : "Codebase analysis: " + displayName + (focus.isEmpty() ? " (" + depth + ")" : " — " + focus);

            String htmlExport = "", htmlUrl = "";
            if (!isSpec && htmlBytesBox[0] != null && htmlBytesBox[0].length > 0) {
                htmlExport = "codezaiku-" + safeToken(target.name()) + "-" + slug + "-" + hash + ".html";
                Export.save(store, new Export.File(htmlExport, "text/html; charset=utf-8", htmlBytesBox[0]));
                htmlUrl = exportUrl(htmlExport);
            }

            String specBundle = "", specBundleUrl = "", specOutDirStr = "", buildCommand = "";
            int milestonesCount = 0;
            if (isSpec) {
                milestonesCount = countMilestones(outDir);
                byte[] zipBytes = zipSpecDirectory(outDir, rawText);
                if (zipBytes != null && zipBytes.length > 0) {
                    specBundle = "codezaiku-spec-" + safeToken(target.name()) + "-" + slug + "-" + hash + ".zip";
                    Export.save(store, new Export.File(specBundle, "application/zip", zipBytes));
                    specBundleUrl = exportUrl(specBundle);
                }
                if (specOutTarget != null) {
                    copySpecDirectory(outDir, specOutTarget, rawText);
                    specOutDirStr = specOutTarget.toString();
                    buildCommand = "codezaiku analyze build \"" + specOutDirStr + "\" -C <new-project-dir> --check \"<test-cmd>\" --max-usd 5 --commit";
                } else if (!specBundle.isEmpty()) {
                    buildCommand = "unzip " + specBundle + " -d ./rebuild-spec && codezaiku analyze build ./rebuild-spec -C <new-project-dir> --check \"<test-cmd>\" --max-usd 5 --commit";
                }
            }

            StringBuilder hdr = new StringBuilder();
            hdr.append("# ").append(docTitle).append("\n\nOrigin: ").append(target.origin())
               .append(subpath.isEmpty() ? "" : " (subpath: " + subpath + ")")
               .append("\nProduced by: CodeZaiku (").append(op).append(", depth=").append(depth)
               .append(focus.isEmpty() ? "" : ", focus=" + focus)
               .append(targetStack.isEmpty() ? "" : ", target=" + targetStack)
               .append(actualCost.isEmpty() ? "" : ", spend=" + actualCost).append(")");
            if (!htmlUrl.isEmpty()) hdr.append("\nInteractive HTML Explorer: ").append(htmlUrl);
            if (!specBundleUrl.isEmpty()) hdr.append("\nRebuild spec bundle: ").append(specBundleUrl).append(milestonesCount > 0 ? " (" + milestonesCount + " milestones)" : "");
            if (!specOutDirStr.isEmpty()) hdr.append("\nRebuild spec folder: ").append(specOutDirStr);
            if (!buildCommand.isEmpty()) hdr.append("\nBuild in CodeZaiku: `").append(buildCommand).append("`");
            hdr.append("\n\n");
            String fullBody = rawText.startsWith("#") ? (htmlUrl.isEmpty() && specBundleUrl.isEmpty() ? rawText : rawText + "\n\n---\n" + hdr.substring(hdr.indexOf("\n\n") + 2)) : hdr + rawText;
            Path rawPath = RawCapture.capture(store, locator, fullBody, docTitle, "codezaiku:" + target.origin(), "repos");
            String rawName = rawPath == null ? "" : rawPath.getFileName().toString();

            String claimTitle = Acquisitions.compress(docTitle, 110);
            String claimId = store.nextFindingId(claimTitle);
            String today = LocalDate.now().toString();
            String excerpt = firstMeaningfulExcerpt(rawText, 900);
            StringBuilder claimBody = new StringBuilder();
            claimBody.append("CodeZaiku produced a ").append(isSpec ? "clean-room rebuild specification" : (focus.isEmpty() ? depth + " architectural analysis" : "\"" + focus + "\" focus lens"))
                     .append(" for ").append(displayName).append(" (").append(target.origin()).append(").\n\n")
                     .append(excerpt).append("\n\nFull document on the shelves: ").append(locator).append('\n');
            if (!htmlUrl.isEmpty()) claimBody.append("Interactive HTML Explorer: ").append(htmlUrl).append('\n');
            if (!specBundleUrl.isEmpty()) claimBody.append("Rebuild spec bundle: ").append(specBundleUrl).append('\n');
            if (!buildCommand.isEmpty()) claimBody.append("Build in CodeZaiku: `").append(buildCommand).append("`\n");
            if (!actualCost.isEmpty()) claimBody.append("CodeZaiku run cost: ").append(actualCost).append('\n');
            String noteText = "op=" + op + "; depth=" + depth + (subpath.isEmpty() ? "" : "; subpath=" + subpath)
                    + "; locator=" + locator
                    + (htmlUrl.isEmpty() ? "" : "; html=" + htmlUrl)
                    + (specBundleUrl.isEmpty() ? "" : "; bundle=" + specBundleUrl)
                    + (actualCost.isEmpty() ? "" : "; cost=" + actualCost);
            Finding claim = new Finding(claimId, claimTitle, List.of(), Finding.State.draft, Finding.ClaimType.interpretation,
                    Finding.Confidence.medium, writer, Instant.now().toString(), today, Finding.Volatility.slow, "",
                    List.of(new Finding.Source(locator, today, "CodeZaiku " + op + " of " + displayName)), List.of(), null,
                    claimBody.toString(), null,
                    List.of(new Finding.Note("codezaiku", writer, today, noteText)));
            store.write(claim);
            try { new LibrarianIndex(store).refresh(line -> { }); } catch (IOException | RuntimeException ignored) { }

            String preview = fullBody.length() <= 6000 ? fullBody : fullBody.substring(0, 6000) + "\n[… full text shelved under " + locator + " …]";
            StringBuilder sum = new StringBuilder();
            sum.append("Shelved ").append(docTitle).append(" as ").append(locator)
               .append(rawName.isEmpty() ? "" : " (" + rawName + ")")
               .append(" with draft claim ").append(claimId).append('.');
            if (!htmlUrl.isEmpty()) sum.append(" Interactive Explorer: ").append(htmlUrl).append('.');
            if (!specBundleUrl.isEmpty()) sum.append(" Spec bundle: ").append(specBundleUrl).append(milestonesCount > 0 ? " (" + milestonesCount + " milestones)." : ".");
            if (!specOutDirStr.isEmpty()) sum.append(" Spec folder: ").append(specOutDirStr).append('.');
            if (!actualCost.isEmpty()) sum.append(" Actual cost: ").append(actualCost).append('.');
            String summary = sum.toString();
            store.circulate("codezaiku", writer + " :: " + summary);
            return new Shelved(locator, rawName, claimId, preview, actualCost, htmlExport, htmlUrl, specBundle, specBundleUrl, specOutDirStr, milestonesCount, buildCommand, summary);
        } finally {
            deleteRecursively(outDir);
        }
    }

    // ---------------------------------------------------------------- cross-repo products topology ($0)

    /**
     * {@code library_repo} / {@code library_survey} {@code op=products}: $0 cross-repo product topology via CodeZaiku's
     * {@code analyze_products} ({@code list}, {@code stitch}, {@code link}, {@code unlink}, {@code ignore-missing}).
     * {@code action=stitch} shelves the stitched Markdown onto collection {@code repos} and exports the interactive HTML Explorer.
     */
    static ObjectNode productsOp(LibraryStore store, Patrons.Patron patron, JsonNode args, ObjectNode r) throws IOException {
        requireKeeper(store, patron);
        if (!available()) throw ProtocolError.unavailable(notInstalledMessage());
        String action = args.path("action").asText("list").strip().toLowerCase(Locale.ROOT);
        if ("ignore".equals(action)) action = "ignore-missing";
        if (!PRODUCT_ACTIONS.contains(action)) {
            throw ProtocolError.invalidArgs("action must be list, stitch, link, unlink or ignore-missing.");
        }
        String productName = args.path("product_name").asText("").strip();
        String target = args.path("target").asText("").strip();
        rejectFlag(productName, "product_name");
        rejectFlag(target, "target");
        List<String> repos = resolveProductRepos(store, args.path("repos"));
        if ("stitch".equals(action) && repos.isEmpty() && target.isEmpty()) {
            throw ProtocolError.invalidArgs("action=stitch needs repos (2+ analyzed repository names/paths) or target (a product id from action=list).");
        }
        if (("link".equals(action) || "unlink".equals(action)) && repos.size() != 2) {
            throw ProtocolError.invalidArgs("action=" + action + " needs repos with exactly 2 repository names or paths.");
        }
        if ("ignore-missing".equals(action) && target.isEmpty()) {
            throw ProtocolError.invalidArgs("action=ignore-missing needs target.");
        }

        ObjectNode czArgs = M.createObjectNode().put("action", action);
        if (!repos.isEmpty()) { ArrayNode arr = czArgs.putArray("repos"); repos.forEach(arr::add); }
        if (!target.isEmpty()) czArgs.put("target", target);
        if (!productName.isEmpty()) czArgs.put("productName", productName);

        r.put("op", "products").put("action", action);
        if (!productName.isEmpty()) r.put("product_name", productName);

        if (!"stitch".equals(action)) {
            CallResult res = invoke(store, "analyze_products", czArgs, QUICK_TIMEOUT, () -> false);
            if (res.error()) throw ProtocolError.unavailable("CodeZaiku analyze_products failed: " + Acquisitions.compress(res.text().strip(), 400));
            r.put("text", res.text().strip());
            r.put("summary", "CodeZaiku cross-repo product topology (" + action + ", $0).");
            return r;
        }

        // action=stitch: render Markdown + HTML at $0, shelve Markdown + draft claim, export HTML Explorer
        Path outDir = Files.createTempDirectory("rz-codezaiku-products-");
        Path outMd = outDir.resolve("PRODUCT.md");
        Path outHtml = outDir.resolve("PRODUCT.html");
        try {
            ObjectNode mdArgs = czArgs.deepCopy().put("out", outMd.toString()).put("format", "md");
            CallResult mdRes = invoke(store, "analyze_products", mdArgs, STATIC_TIMEOUT, () -> false);
            if (mdRes.error()) throw ProtocolError.unavailable("CodeZaiku analyze_products stitch failed: " + Acquisitions.compress(mdRes.text().strip(), 500));
            String rawText = Files.isRegularFile(outMd) ? Files.readString(outMd, StandardCharsets.UTF_8).strip() : mdRes.text().strip();
            if (rawText.isBlank()) rawText = mdRes.text().strip();
            if (rawText.isBlank()) throw ProtocolError.unavailable("CodeZaiku analyze_products stitch returned no text.");

            String htmlExport = "", htmlUrl = "";
            try {
                ObjectNode htmlArgs = czArgs.deepCopy().put("out", outHtml.toString()).put("format", "html");
                CallResult htmlRes = invoke(store, "analyze_products", htmlArgs, STATIC_TIMEOUT, () -> false);
                if (!htmlRes.error() && Files.isRegularFile(outHtml) && Files.size(outHtml) > 0) {
                    byte[] htmlBytes = Files.readAllBytes(outHtml);
                    String label = !productName.isEmpty() ? productName : (!target.isEmpty() ? target : String.join("-", repos));
                    htmlExport = "codezaiku-product-" + safeToken(label) + "-" + Conversations.hash8(rawText) + ".html";
                    Export.save(store, new Export.File(htmlExport, "text/html; charset=utf-8", htmlBytes));
                    htmlUrl = exportUrl(htmlExport);
                }
            } catch (IOException | RuntimeException ignored) { }

            String label = !productName.isEmpty() ? productName : (!target.isEmpty() ? target : String.join(" + ", repos));
            String slug = safeToken(label);
            String hash = Conversations.hash8(rawText);
            String locator = "codezaiku://products/" + slug + "-" + hash;
            String docTitle = "Cross-repo product topology: " + label;
            String body = rawText.startsWith("#") ? (htmlUrl.isEmpty() ? rawText : rawText + "\n\nInteractive HTML Explorer: " + htmlUrl + "\n")
                    : "# " + docTitle + "\n\nProduced by: CodeZaiku (analyze_products stitch, $0)" + (htmlUrl.isEmpty() ? "" : "\nInteractive HTML Explorer: " + htmlUrl) + "\n\n" + rawText;
            Path rawPath = RawCapture.capture(store, locator, body, docTitle, "codezaiku:products:" + label, "repos");
            String rawName = rawPath == null ? "" : rawPath.getFileName().toString();

            String claimTitle = Acquisitions.compress(docTitle, 110);
            String claimId = store.nextFindingId(claimTitle);
            String today = LocalDate.now().toString();
            String claimBody = "CodeZaiku stitched a $0 cross-repo product topology for " + label + ".\n\n"
                    + firstMeaningfulExcerpt(rawText, 900) + "\n\nFull document on the shelves: " + locator + "\n"
                    + (htmlUrl.isEmpty() ? "" : "Interactive HTML Explorer: " + htmlUrl + "\n");
            Finding claim = new Finding(claimId, claimTitle, List.of(), Finding.State.draft, Finding.ClaimType.interpretation,
                    Finding.Confidence.medium, patron.writer(), Instant.now().toString(), today, Finding.Volatility.slow, "",
                    List.of(new Finding.Source(locator, today, "CodeZaiku cross-repo stitch: " + label)), List.of(), null,
                    claimBody, null,
                    List.of(new Finding.Note("codezaiku", patron.writer(), today, "op=products; action=stitch; locator=" + locator + (htmlUrl.isEmpty() ? "" : "; html=" + htmlUrl))));
            store.write(claim);
            try { new LibrarianIndex(store).refresh(line -> { }); } catch (IOException | RuntimeException ignored) { }

            r.put("raw", rawName).put("locator", locator).put("claim_id", claimId);
            if (!htmlExport.isEmpty()) { r.put("html_export", htmlExport); r.put("html_url", htmlUrl); }
            r.put("text", body.length() <= 6000 ? body : body.substring(0, 6000) + "\n[… full text shelved under " + locator + " …]");
            r.put("summary", "Shelved " + docTitle + " as " + locator + (rawName.isEmpty() ? "" : " (" + rawName + ")") + " with draft claim " + claimId
                    + (htmlUrl.isEmpty() ? "." : ". Interactive Explorer: " + htmlUrl + "."));
            r.put("next", htmlUrl.isEmpty() ? "library_get opens the shelved topology or draft claim." : "Open " + htmlUrl + " for the interactive multi-repo HTML Explorer, or library_get to read the shelved Markdown.");
            store.circulate("codezaiku", patron.label() + " :: " + r.path("summary").asText());
            return r;
        } finally {
            deleteRecursively(outDir);
        }
    }

    private static List<String> resolveProductRepos(LibraryStore store, JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) return out;
        for (JsonNode item : node) {
            String s = item.asText("").strip();
            if (s.isEmpty()) continue;
            rejectFlag(s, "repos");
            if (s.contains("/") || s.contains("\\") || s.startsWith("~") || s.equals(".") || s.equals("..")) {
                Path p = Path.of(s.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize();
                OwnFolders.refuse(p, store);
                if (!Files.isDirectory(p)) throw ProtocolError.invalidArgs("repos entry is not a folder: " + p);
                out.add(p.toString());
            } else {
                Path cloned = store.rawDir().resolve("repos").resolve(s);
                out.add(Files.isDirectory(cloned) && !Layer.wrapped(cloned) ? cloned.toAbsolutePath().normalize().toString() : s);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- headless Chromium UI audit ($0)

    /**
     * {@code library_survey} / {@code library_repo} {@code op=ui_audit}: $0 native headless Chromium UI audit via
     * {@code codezaiku ui-audit}. Captures screenshots into the library's {@link Images} store, shelves the scorecard
     * and findings, and files a draft claim.
     */
    static ObjectNode uiAuditOp(LibraryStore store, Patrons.Patron patron, JsonNode args, ObjectNode r) throws IOException {
        requireKeeper(store, patron);
        if (!available()) throw ProtocolError.unavailable(notInstalledMessage());
        String urlArg = args.path("url").asText("").strip();
        String pathArg = args.path("path").asText("").strip();
        if (urlArg.isEmpty() && pathArg.isEmpty()) {
            throw ProtocolError.invalidArgs("Give url (http:// or https://) or path (a local .html file) for ui_audit.");
        }
        String target;
        String label;
        boolean isUrl = !urlArg.isEmpty();
        if (isUrl) {
            target = validateUiAuditUrl(urlArg);
            label = target;
        } else {
            rejectFlag(pathArg, "path");
            Path p = Path.of(pathArg.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize();
            OwnFolders.refuse(p, store);
            if (!Files.isRegularFile(p)) throw ProtocolError.invalidArgs(p + " is not a file.");
            target = p.toString();
            label = p.getFileName().toString();
        }

        boolean dark = args.path("dark").asBoolean(true);
        boolean mobile = args.path("mobile").asBoolean(true);
        boolean wireframe = args.path("wireframe").asBoolean(false);
        int settleMs = Math.max(100, Math.min(15_000, args.path("settle_ms").asInt(900)));
        String collection = "repo".equalsIgnoreCase(args.path("kind").asText("")) ? "repos" : "sites";

        Path outDir = Files.createTempDirectory("rz-codezaiku-uiaudit-");
        try {
            List<String> cliArgs = new ArrayList<>();
            cliArgs.add("ui-audit");
            cliArgs.add(target);
            cliArgs.add("--out");
            cliArgs.add(outDir.toString());
            cliArgs.add("--settle-ms");
            cliArgs.add(String.valueOf(settleMs));
            if (!dark) cliArgs.add("--no-dark");
            if (!mobile) cliArgs.add("--no-mobile");
            if (wireframe) cliArgs.add("--wireframe");
            cliArgs.add("--json");

            CliResult res = runCli(store, cliArgs, STATIC_TIMEOUT, () -> false);
            JsonNode report = parseUiAuditJson(res.stdout());
            if (report == null || !report.has("scorecard")) {
                String errMsg = !res.stderr().isBlank() ? res.stderr().strip() : res.stdout().strip();
                throw ProtocolError.unavailable("CodeZaiku ui-audit failed: " + Acquisitions.compress(errMsg.isEmpty() ? "no scorecard returned (exit " + res.exitCode() + ")" : errMsg, 500));
            }

            // Keep captured PNG screenshots inside RZ's encrypted-safe Images store
            ArrayNode shots = M.createArrayNode();
            List<Path> pngs = collectAuditPngs(outDir, report);
            String pageUrl = isUrl ? target : "file://" + target;
            for (Path png : pngs) {
                byte[] bytes = Files.readAllBytes(png);
                if (bytes.length == 0) continue;
                String shotLabel = png.getFileName().toString().replaceFirst("(?i)\\.png$", "");
                String shotLocator = "codezaiku://ui-audit/" + safeToken(label) + "/" + shotLabel;
                Images.Found f = new Images.Found(shotLocator, pageUrl, "UI audit screenshot (" + shotLabel + "): " + label, "codezaiku-ui-audit", 0, 0, "", LocalDate.now().toString());
                try {
                    Images.Kept kept = Images.keep(store, f, new Images.Fetched(bytes, "image/png"),
                            "Headless Chromium UI audit screenshot (" + shotLabel + ") of " + label, collection, null);
                    shots.addObject().put("label", shotLabel).put("image", kept.file()).put("url", kept.url()).put("id", kept.id());
                } catch (IOException ignored) { }
            }

            JsonNode sc = report.path("scorecard");
            int total = sc.path("total").asInt(0);
            int max = sc.path("max").asInt(20);
            String band = sc.path("band").asText("");
            int p0 = sc.path("p0").asInt(sc.path("p0Count").asInt(0));
            int p1 = sc.path("p1").asInt(sc.path("p1Count").asInt(0));
            int p2 = sc.path("p2").asInt(sc.path("p2Count").asInt(0));
            int p3 = sc.path("p3").asInt(sc.path("p3Count").asInt(0));

            String md = formatUiAuditMarkdown(label, report, shots);
            String hash = Conversations.hash8(md);
            String locator = "codezaiku://ui-audit/" + safeToken(label) + "-" + hash;
            String docTitle = "UI audit: " + label + " (" + total + "/" + max + (band.isEmpty() ? "" : " " + band) + ")";
            Path rawPath = RawCapture.capture(store, locator, md, docTitle, "codezaiku:ui-audit:" + label, collection);
            String rawName = rawPath == null ? "" : rawPath.getFileName().toString();

            String claimTitle = Acquisitions.compress(docTitle, 110);
            String claimId = store.nextFindingId(claimTitle);
            String today = LocalDate.now().toString();
            String claimBody = "CodeZaiku ran a $0 headless Chromium UI audit of " + label + ".\n\n"
                    + "Score: " + total + "/" + max + (band.isEmpty() ? "" : " (" + band + ")")
                    + " — layout " + sc.path("layout").asInt(0) + "/4, theme " + sc.path("theme").asInt(0)
                    + "/4, contrast " + sc.path("contrast").asInt(0) + "/4, responsive " + sc.path("responsive").asInt(0)
                    + "/4, craft " + sc.path("craft").asInt(0) + "/4.\n"
                    + "Findings: " + p0 + " P0, " + p1 + " P1, " + p2 + " P2, " + p3 + " P3. Screenshots kept: " + shots.size() + ".\n\n"
                    + "Full report on the shelves: " + locator + "\n";
            Finding claim = new Finding(claimId, claimTitle, List.of(), Finding.State.draft, Finding.ClaimType.extraction,
                    Finding.Confidence.high, patron.writer(), Instant.now().toString(), today, Finding.Volatility.fast, "",
                    List.of(new Finding.Source(locator, today, "CodeZaiku headless Chromium UI audit of " + label)), List.of(), null,
                    claimBody, null,
                    List.of(new Finding.Note("codezaiku", patron.writer(), today, "op=ui_audit; score=" + total + "/" + max + "; locator=" + locator)));
            store.write(claim);
            try { new LibrarianIndex(store).refresh(line -> { }); } catch (IOException | RuntimeException ignored) { }

            r.put("op", "ui_audit").put("target", target);
            if (isUrl) r.put("url", target);
            r.set("scorecard", sc);
            if (report.has("viewports")) r.set("viewports", report.get("viewports"));
            if (report.has("findings")) r.set("findings", report.get("findings"));
            r.set("screenshots", shots);
            r.put("raw", rawName).put("locator", locator).put("claim_id", claimId);
            r.put("text", md.length() <= 6000 ? md : md.substring(0, 6000) + "\n[… full report shelved under " + locator + " …]");
            r.put("summary", "UI audit of " + label + ": " + total + "/" + max + (band.isEmpty() ? "" : " (" + band + ")")
                    + " (" + p0 + " P0, " + p1 + " P1, " + p2 + " P2, " + p3 + " P3; " + shots.size() + " screenshot" + (shots.size() == 1 ? "" : "s") + " kept). Shelved as " + locator + " with draft claim " + claimId + ".");
            r.put("next", "library_get opens the shelved audit report; screenshots are served under /images/.");
            store.circulate("codezaiku", patron.label() + " :: " + r.path("summary").asText());
            return r;
        } finally {
            deleteRecursively(outDir);
        }
    }

    /** Validates a URL for {@code op=ui_audit}: enforces http(s), {@link Outbound#check}, and {@link Fetch#refusal} (allowing keeper loopback on non-gated home machines when not hitting an own service). */
    static String validateUiAuditUrl(String rawUrl) {
        String s = rawUrl == null ? "" : rawUrl.strip();
        rejectFlag(s, "url");
        URI uri;
        try { uri = URI.create(s); }
        catch (IllegalArgumentException e) { throw ProtocolError.invalidArgs("Not a valid address: " + s); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) throw ProtocolError.invalidArgs("ui_audit url must start with http:// or https://.");
        if (uri.getHost() == null || uri.getHost().isBlank()) throw ProtocolError.invalidArgs("ui_audit url has no host.");
        try { Outbound.check(uri); }
        catch (Outbound.NotOpened e) { throw ProtocolError.forbidden(e.getMessage()); }
        String refusal = Fetch.refusal(uri);
        if (refusal != null) {
            boolean loopbackOnly = refusal.contains("loopback address");
            boolean allowLocal = loopbackOnly && !Fetch.throughGate()
                    && !"deny".equalsIgnoreCase(Config.get("RESEARCHZOSHO_FETCH_PRIVATE", "").strip())
                    && !isOwnServiceAuthority(uri);
            if (!allowLocal) throw ProtocolError.forbidden("Refused ui_audit address: " + refusal);
        }
        return uri.toString();
    }

    private static boolean isOwnServiceAuthority(URI uri) {
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
        String auth = "loopback:" + port;
        return Fetch.ownServiceAuthorities().contains(auth);
    }

    private static JsonNode parseUiAuditJson(String stdout) {
        if (stdout == null || stdout.isBlank()) return null;
        int start = stdout.indexOf('{');
        int end = stdout.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try { return M.readTree(stdout.substring(start, end + 1)); }
        catch (IOException e) { return null; }
    }

    private static List<Path> collectAuditPngs(Path outDir, JsonNode report) {
        List<Path> out = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (JsonNode vp : report.path("viewports")) {
            String sp = vp.path("screenshot").asText(vp.path("screenshotPath").asText("")).strip();
            if (!sp.isEmpty()) {
                Path p = Path.of(sp).toAbsolutePath().normalize();
                if (p.startsWith(outDir.toAbsolutePath().normalize()) && Files.isRegularFile(p) && seen.add(p)) out.add(p);
            }
        }
        try (Stream<Path> s = Files.list(outDir)) {
            for (Path p : s.filter(x -> Files.isRegularFile(x) && x.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png")).sorted().toList()) {
                Path n = p.toAbsolutePath().normalize();
                if (seen.add(n)) out.add(n);
            }
        } catch (IOException ignored) { }
        return out;
    }

    private static String formatUiAuditMarkdown(String label, JsonNode report, ArrayNode shots) {
        JsonNode sc = report.path("scorecard");
        StringBuilder sb = new StringBuilder();
        sb.append("# UI Audit: ").append(label).append("\n\n");
        sb.append("Produced by: CodeZaiku native headless Chromium auditor (`codezaiku ui-audit`, $0)\n\n");
        sb.append("## Scorecard\n\n");
        sb.append("- **Total:** ").append(sc.path("total").asInt(0)).append("/").append(sc.path("max").asInt(20));
        if (!sc.path("band").asText("").isEmpty()) sb.append(" (").append(sc.path("band").asText()).append(")");
        sb.append('\n');
        sb.append("- **Layout:** ").append(sc.path("layout").asInt(0)).append("/4 · **Theme:** ").append(sc.path("theme").asInt(0))
          .append("/4 · **Contrast:** ").append(sc.path("contrast").asInt(0)).append("/4 · **Responsive:** ").append(sc.path("responsive").asInt(0))
          .append("/4 · **Craft:** ").append(sc.path("craft").asInt(0)).append("/4\n\n");
        if (report.path("viewports").isArray() && !report.path("viewports").isEmpty()) {
            sb.append("## Viewports\n\n");
            for (JsonNode vp : report.path("viewports")) {
                sb.append("- **").append(vp.path("label").asText("viewport")).append("/").append(vp.path("theme").asText("light"))
                  .append("** (").append(vp.path("width").asInt(0)).append("×").append(vp.path("height").asInt(0)).append("): ")
                  .append("overflow ").append(vp.path("horizontalOverflowPx").asInt(0)).append("px");
                if (vp.has("consoleErrors")) sb.append(", console errors ").append(vp.path("consoleErrors").size());
                if (vp.has("pageErrors")) sb.append(", page errors ").append(vp.path("pageErrors").size());
                sb.append('\n');
            }
            sb.append('\n');
        }
        if (report.path("findings").isArray() && !report.path("findings").isEmpty()) {
            sb.append("## Findings\n\n");
            for (JsonNode f : report.path("findings")) {
                sb.append("- **[").append(f.path("severity").asText("P2")).append("]** (")
                  .append(f.path("ruleId").asText("")).append(" · ").append(f.path("viewport").asText("")).append("/").append(f.path("theme").asText("")).append(") ")
                  .append(f.path("message").asText(""));
                if (!f.path("evidence").asText("").isBlank()) sb.append(" — ").append(f.path("evidence").asText());
                sb.append('\n');
            }
            sb.append('\n');
        }
        if (!shots.isEmpty()) {
            sb.append("## Screenshots\n\n");
            for (JsonNode sh : shots) {
                sb.append("![").append(sh.path("label").asText("screenshot")).append("](").append(sh.path("url").asText()).append(")\n\n");
            }
        }
        return sb.toString().strip() + "\n";
    }

    // ---------------------------------------------------------------- export & bundle helpers

    private static byte[] tryExportHtml(LibraryStore store, Path scopedRepoDir, Path outHtml, BooleanSupplier stop) {
        try {
            CliResult res = runCli(store, List.of("analyze", "export", scopedRepoDir.toString(), "--format", "html", "--out", outHtml.toString()), QUICK_TIMEOUT, stop);
            if (res.exitCode() == 0 && Files.isRegularFile(outHtml) && Files.size(outHtml) > 0) {
                return Files.readAllBytes(outHtml);
            }
        } catch (IOException | RuntimeException ignored) { }
        return null;
    }

    static Path resolveSpecOutDir(LibraryStore store, String raw) {
        rejectFlag(raw, "out_dir");
        Path p = Path.of(raw.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize();
        OwnFolders.refuse(p, store);
        if (store != null) {
            Path root = Path.of(store.root().toString()).toAbsolutePath().normalize();
            if (p.equals(root) || p.startsWith(root)) {
                throw ProtocolError.invalidArgs("out_dir must be outside the library folder; omit out_dir to keep a downloadable bundle under /exports/.");
            }
        }
        if (Files.isRegularFile(p)) throw ProtocolError.invalidArgs("out_dir is an existing file; give a folder path: " + p);
        return p;
    }

    private static int countMilestones(Path outDir) {
        Path ms = outDir.resolve("milestones");
        if (!Files.isDirectory(ms)) return 0;
        try (Stream<Path> s = Files.list(ms)) { return (int) s.filter(Files::isRegularFile).count(); }
        catch (IOException e) { return 0; }
    }

    private static byte[] zipSpecDirectory(Path outDir, String fallbackMd) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int entries = 0;
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (String top : List.of("REBUILD_SPEC.md", "rebuild-spec.json")) {
                Path p = outDir.resolve(top);
                if (Files.isRegularFile(p)) {
                    zos.putNextEntry(new ZipEntry(top));
                    zos.write(Files.readAllBytes(p));
                    zos.closeEntry();
                    entries++;
                }
            }
            Path msDir = outDir.resolve("milestones");
            if (Files.isDirectory(msDir)) {
                List<Path> ms;
                try (Stream<Path> s = Files.list(msDir)) { ms = s.filter(Files::isRegularFile).sorted().toList(); }
                for (Path m : ms) {
                    zos.putNextEntry(new ZipEntry("milestones/" + m.getFileName()));
                    zos.write(Files.readAllBytes(m));
                    zos.closeEntry();
                    entries++;
                }
            }
            if (entries == 0 && fallbackMd != null && !fallbackMd.isBlank()) {
                zos.putNextEntry(new ZipEntry("REBUILD_SPEC.md"));
                zos.write(fallbackMd.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                entries++;
            }
        } catch (IOException ignored) { return null; }
        return entries == 0 ? null : baos.toByteArray();
    }

    private static void copySpecDirectory(Path srcDir, Path dstDir, String fallbackMd) throws IOException {
        Files.createDirectories(dstDir);
        boolean any = false;
        for (String top : List.of("REBUILD_SPEC.md", "rebuild-spec.json")) {
            Path p = srcDir.resolve(top);
            if (Files.isRegularFile(p)) {
                Files.write(dstDir.resolve(top), Files.readAllBytes(p));
                any = true;
            }
        }
        Path srcMs = srcDir.resolve("milestones");
        if (Files.isDirectory(srcMs)) {
            Path dstMs = dstDir.resolve("milestones");
            Files.createDirectories(dstMs);
            List<Path> ms;
            try (Stream<Path> s = Files.list(srcMs)) { ms = s.filter(Files::isRegularFile).sorted().toList(); }
            for (Path m : ms) {
                Files.write(dstMs.resolve(m.getFileName()), Files.readAllBytes(m));
                any = true;
            }
        }
        if (!any && fallbackMd != null && !fallbackMd.isBlank()) {
            Files.writeString(dstDir.resolve("REBUILD_SPEC.md"), fallbackMd, StandardCharsets.UTF_8);
        }
    }

    private static String exportUrl(String name) {
        return "/exports/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String safeToken(String raw) {
        String s = (raw == null ? "" : raw).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (s.length() > 32) s = s.substring(0, 32).replaceAll("-+$", "");
        return s.isEmpty() ? "item" : s;
    }

    /** Extracts a concise actual spend line from CodeZaiku's output ({@code LLM calls · ... · $X.XX} or {@code cost: $X.XX}). */
    static String extractActualCostLine(String mcpText, String rawText) {
        for (String src : new String[]{mcpText, rawText}) {
            if (src == null || src.isBlank()) continue;
            for (String line : src.split("\\R")) {
                String l = line.strip();
                if (l.isEmpty() || !l.contains("$")) continue;
                String low = l.toLowerCase(Locale.ROOT);
                if (low.contains("llm call") || low.contains("total cost") || low.contains("actual cost") || low.contains("cost: $")) {
                    return Acquisitions.compress(l.replaceAll("\\s{2,}", " "), 140);
                }
            }
        }
        return "";
    }

    private static String readOutputFiles(Path outDir, Path primary) {
        StringBuilder sb = new StringBuilder();
        try {
            if (Files.isRegularFile(primary)) sb.append(Files.readString(primary, StandardCharsets.UTF_8).strip());
            Path milestones = outDir.resolve("milestones");
            if (Files.isDirectory(milestones)) {
                List<Path> ms;
                try (Stream<Path> s = Files.list(milestones)) { ms = s.filter(Files::isRegularFile).sorted().toList(); }
                if (!ms.isEmpty()) {
                    sb.append("\n\n## Milestones\n");
                    for (Path m : ms) {
                        sb.append("\n### ").append(m.getFileName()).append("\n\n")
                          .append(Files.readString(m, StandardCharsets.UTF_8).strip()).append('\n');
                    }
                }
            }
        } catch (IOException ignored) { }
        return sb.toString().strip();
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> all = walk.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path p : all) Files.deleteIfExists(p);
        } catch (IOException ignored) { }
    }

    private static String slugOf(String op, String subpath, String depth, String focus, String targetStack) {
        String core = focus.isEmpty() ? (targetStack.isEmpty() ? depth : depth + "-" + targetStack) : focus;
        String raw = subpath == null || subpath.isEmpty() ? core : subpath + "-" + core;
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (s.length() > 36) s = s.substring(0, 36).replaceAll("-+$", "");
        return s.isEmpty() ? op : s;
    }

    private static String firstMeaningfulExcerpt(String text, int maxChars) {
        String cleaned = text.replaceAll("(?m)^#+\\s*", "").trim();
        return cleaned.length() <= maxChars ? cleaned : cleaned.substring(0, maxChars).stripTrailing() + "…";
    }

    static String notInstalledMessage() {
        return "CodeZaiku was not found on this computer (or is turned off in the codezaiku setting). Install CodeZaiku (codezaiku.org) or set codezaiku to its launcher path.";
    }
}
