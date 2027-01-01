package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Local model installation, switching, stopping, uninstalling and pruning driven through the protocol, chat and web UI (single-user
 * keeper only; never under an account service or from a paired phone). Downloads and setups run as background jobs ({@link #JOB_KIND}) so
 * multi-gigabyte Hugging Face downloads report progress without timing out a request and work even when no model currently answers.
 */
final class ModelInstall {

    private ModelInstall() { }

    static final String JOB_KIND = "model-install";
    private static final ObjectMapper M = new ObjectMapper();

    /** Runs a queued model-install job; tests replace this seam to test the full job lifecycle without downloading gigabytes. */
    @FunctionalInterface
    interface Runner {
        String run(LibraryStore store, ObjectNode job, Consumer<String> progress, BooleanSupplier stopped) throws IOException;
    }

    static volatile Runner RUNNER = ModelInstall::runReal;

    /** Validated plan for an install or switch before any job is queued or any download starts. */
    record Plan(String label, String model, String file, String hfRepo, String hfFile, String hfRevision, String hfSha256,
                long bytes, boolean measured, boolean switching, String gpu, int idleMinutes, boolean share, boolean alreadyOnDisk, String summary) {
        double downloadGb() { return bytes > 0 ? Math.round((bytes / 1e9) * 10.0) / 10.0 : 0; }
    }

    /** Validate an install request and compute what would be downloaded and installed. */
    static Plan plan(LibraryStore store, JsonNode args) throws IOException {
        if (!Helpers.localAllowed()) throw ProtocolError.forbidden(Helpers.localRefusedSaid("a model server"));
        String unsupported = ModelServer.unsupported();
        if (unsupported != null) throw ProtocolError.invalidArgs("Local model install is not available here: " + unsupported + ".");
        String modelArg = args.path("model").asText("").strip();
        String fileArg = args.path("file").asText("").strip();
        String hfRepo = args.path("hf_repo").asText("").strip();
        String hfFile = args.path("hf_file").asText("").strip();
        String gpu = args.path("gpu").asText("all").strip();
        if (gpu.isEmpty()) gpu = "all";
        Integer idleDefault = ModelServer.idleSet();
        int idle = args.hasNonNull("idle_minutes") && args.path("idle_minutes").canConvertToInt()
                ? Math.max(0, args.path("idle_minutes").asInt()) : (idleDefault != null ? idleDefault : ModelServer.DEFAULT_IDLE_MINUTES);
        boolean share = args.path("share").asBoolean(false);
        String noCard = ModelServer.cardMissing(gpu);
        if (noCard != null) throw ProtocolError.invalidArgs(noCard);

        Path dir = ModelServer.dir();
        boolean oursInstalled = Files.exists(dir.resolve("plan.properties")) && !ModelServer.setUpByAnother(dir);
        String currentInstalled = "";
        if (oursInstalled) {
            try { currentInstalled = ModelServer.readPlan(dir).getOrDefault("name", ""); } catch (IOException ignored) { }
        }

        // 1. Custom pinned Hugging Face GGUF
        if (!hfRepo.isEmpty() || !hfFile.isEmpty()) {
            if (hfRepo.isEmpty() || hfFile.isEmpty()) throw ProtocolError.invalidArgs("Installing a Hugging Face GGUF needs both hf_repo (owner/repo) and hf_file (the .gguf filename).");
            ModelLookup.HfFile resolved;
            try { resolved = ModelLookup.resolveHfFile(hfRepo, hfFile); }
            catch (IllegalArgumentException e) { throw ProtocolError.invalidArgs(e.getMessage()); }
            if (ModelServer.rowBefore(ModelServer.budgetGb(gpu), ModelServer.ramGb()) == null)
                throw ProtocolError.invalidArgs("This machine does not have enough memory for a local model.");
            Path target = ModelServer.modelsDir().resolve(Path.of(resolved.file()).getFileName());
            boolean onDisk = Files.isRegularFile(target) && Files.size(target) == resolved.bytes();
            String label = resolved.file() + " from " + resolved.repo();
            double gb = Math.round((resolved.bytes() / 1e9) * 10.0) / 10.0;
            String summary = (oursInstalled ? "Switch the local model server to " : "Download and install ")
                    + label + (onDisk ? " (already on disk)" : " (about " + gb + " GB, verified by SHA-256)")
                    + ". Note: this Hugging Face GGUF is unmeasured by ResearchZosho.";
            return new Plan(label, "", "", resolved.repo(), resolved.file(), resolved.revision(), resolved.sha256(),
                    resolved.bytes(), false, oursInstalled, gpu, idle, share, onDisk, summary);
        }

        // 2. Existing local .gguf file on disk
        if (!fileArg.isEmpty()) {
            Path p = Path.of(fileArg).toAbsolutePath().normalize();
            if (store != null) OwnFolders.refuse(p, store);
            if (!Files.isRegularFile(p)) throw ProtocolError.invalidArgs("No such file: " + p);
            if (!p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf"))
                throw ProtocolError.invalidArgs("A local model file must be a .gguf file: " + p.getFileName());
            if (ModelServer.rowBefore(ModelServer.budgetGb(gpu), ModelServer.ramGb()) == null)
                throw ProtocolError.invalidArgs("This machine does not have enough memory for a local model.");
            long bytes = Files.size(p);
            String label = p.getFileName().toString();
            String summary = (oursInstalled ? "Switch the local model server to " : "Set up the local model server with ") + p + ".";
            return new Plan(label, "", p.toString(), "", "", "", "", bytes, false, oursInstalled, gpu, idle, share, true, summary);
        }

        // 3. Measured pinned row (named or suggested for this machine)
        ModelServer.Row named = null;
        if (!modelArg.isEmpty()) {
            for (ModelServer.Row row : ModelServer.ROWS) if (row.name().equalsIgnoreCase(modelArg)) { named = row; break; }
            if (named == null) throw ProtocolError.invalidArgs("No measured local model is named " + modelArg + ". Measured models: "
                    + String.join(", ", ModelServer.ROWS.stream().map(ModelServer.Row::name).toList()) + ". For another GGUF on Hugging Face, pass hf_repo and hf_file (lookup with drive=\"gguf\" first).");
        }
        ModelServer.Fit fit = ModelServer.suggested(named, gpu);
        if (fit == null) throw ProtocolError.invalidArgs(ModelServer.noneFitsSaid(named, gpu));
        ModelServer.Row base = ModelServer.baseRow(fit.row().name());
        boolean switching = oursInstalled && !base.name().equals(currentInstalled);
        Path target = ModelServer.modelsDir().resolve(base.file());
        long bytes = base.bytes() + (ModelServer.VISION.containsKey(base.name()) ? ModelServer.VISION.get(base.name()).bytes() : 0L);
        boolean onDisk = Files.isRegularFile(target) && Files.size(target) == base.bytes();
        double gb = Math.round((bytes / 1e9) * 10.0) / 10.0;
        String summary = (switching ? "Switch the local model from " + currentInstalled + " to " : "Install ")
                + base.name() + (onDisk ? " (weights already on disk)" : " (about " + gb + " GB download, verified by SHA-256)")
                + ", sized for " + ModelServer.requests(fit.row().parallel()) + " (ctx " + fit.row().ctx() + ").";
        return new Plan(base.name(), base.name(), "", "", "", "", "", bytes, true, switching, gpu, idle, share, onDisk, summary);
    }

    /** Plain-English confirmation phrase shown in chat before the user says yes. */
    static String confirmPhrase(LibraryStore store, JsonNode args) {
        try {
            Plan p = plan(store, args);
            return p.summary();
        } catch (Exception e) {
            String m = args.path("model").asText(args.path("hf_file").asText(args.path("file").asText("")));
            return m.isEmpty() ? "download and install the recommended local model on this computer"
                    : "download and install " + m + " on this computer";
        }
    }

    /** File a background model-install job and return the protocol response. */
    static ObjectNode fileInstall(LibraryStore store, Patrons.Patron patron, JsonNode args, ObjectNode r) throws IOException {
        if (store == null) throw ProtocolError.invalidArgs("Installing a model as a background job needs a library. From the terminal, run: researchzosho model install.");
        Plan p = plan(store, args);
        ObjectNode jobArgs = M.createObjectNode();
        jobArgs.put("label", p.label());
        if (!p.model().isEmpty()) jobArgs.put("model", p.model());
        if (!p.file().isEmpty()) jobArgs.put("file", p.file());
        if (!p.hfRepo().isEmpty()) {
            jobArgs.put("hf_repo", p.hfRepo());
            jobArgs.put("hf_file", p.hfFile());
            jobArgs.put("hf_revision", p.hfRevision());
            jobArgs.put("hf_sha256", p.hfSha256());
            jobArgs.put("bytes", p.bytes());
        }
        jobArgs.put("measured", p.measured());
        jobArgs.put("switching", p.switching());
        jobArgs.put("gpu", p.gpu());
        jobArgs.put("idle_minutes", p.idleMinutes());
        jobArgs.put("share", p.share());
        String id = new Jobs(store, j -> "").submit(JOB_KIND, patron == null ? "person" : patron.did(), jobArgs);
        r.put("job_id", id);
        r.put("kind", JOB_KIND);
        r.put("model", p.label());
        r.put("measured", p.measured());
        r.put("switching", p.switching());
        if (p.bytes() > 0) r.put("download_gb", p.downloadGb());
        r.put("already_on_disk", p.alreadyOnDisk());
        r.put("note", "Started " + id + ": " + p.summary() + " Progress is tracked in this job; library_job follows it.");
        r.put("summary", p.summary());
        return r;
    }

    /** Execute a queued model-install job on a daemon worker. */
    static String runJob(LibraryStore store, ObjectNode job, Consumer<String> progress, BooleanSupplier stopped) throws IOException {
        return RUNNER.run(store, job, progress, stopped);
    }

    private static String runReal(LibraryStore store, ObjectNode job, Consumer<String> progress, BooleanSupplier stopped) throws IOException {
        ObjectNode a = (ObjectNode) job.path("args");
        String model = a.path("model").asText("").strip();
        String file = a.path("file").asText("").strip();
        String hfRepo = a.path("hf_repo").asText("").strip();
        String hfFile = a.path("hf_file").asText("").strip();
        String hfRev = a.path("hf_revision").asText("").strip();
        String hfSha = a.path("hf_sha256").asText("").strip();
        long bytes = a.path("bytes").asLong(0);
        String gpu = a.path("gpu").asText("all");
        int idle = a.path("idle_minutes").asInt(ModelServer.DEFAULT_IDLE_MINUTES);
        boolean share = a.path("share").asBoolean(false);
        boolean switching = a.path("switching").asBoolean(false);
        StringBuilder log = new StringBuilder();
        PrintStream out = lineStream(line -> {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                log.append(trimmed).append('\n');
                progress.accept(trimmed);
            }
        });
        try {
            String res;
            if (!hfRepo.isEmpty() && !hfFile.isEmpty()) {
                Files.createDirectories(ModelServer.modelsDir());
                Path dest = ModelServer.modelsDir().resolve(Path.of(hfFile).getFileName());
                if (!Files.isRegularFile(dest) || Files.size(dest) != bytes) {
                    progress.accept("Downloading " + hfFile + " from " + hfRepo + " (about " + Math.round((bytes / 1e9) * 10.0) / 10.0 + " GB)...");
                    ModelServer.fetchPinned(ModelServer.fileUrl(hfRepo, hfRev, hfFile), dest, bytes, hfSha, out);
                } else {
                    progress.accept(hfFile + " is already on disk, skipping download.");
                }
                if (stopped.getAsBoolean()) return "stopped before switching";
                if (switching) {
                    String gone = ModelServer.uninstall(true);
                    if (gone.startsWith("!")) throw new Jobs.Failure(gone.substring(1));
                }
                res = ModelServer.install(dest, null, gpu, idle, share, true, out);
            } else if (!file.isEmpty()) {
                if (switching) {
                    String gone = ModelServer.uninstall(true);
                    if (gone.startsWith("!")) throw new Jobs.Failure(gone.substring(1));
                }
                res = ModelServer.install(Path.of(file), null, gpu, idle, share, true, out);
            } else if (switching && !model.isEmpty()) {
                res = ModelServer.switchTo(model, out);
            } else {
                ModelServer.Row named = null;
                for (ModelServer.Row row : ModelServer.ROWS) if (row.name().equalsIgnoreCase(model)) { named = row; break; }
                res = ModelServer.install(null, named, gpu, idle, share, true, out);
            }
            if (res.startsWith("!")) throw new Jobs.Failure(res.substring(1));
            Pages.DRIVE_UP.forget();
            return "The library now uses " + res + " at " + Config.get("RESEARCHZOSHO_DRIVE", ModelServer.URL) + ".";
        } catch (Jobs.Failure f) {
            throw f;
        } catch (Exception e) {
            throw new Jobs.Failure(e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            out.flush();
        }
    }

    /** Stop, uninstall, or prune the local model server. */
    static ObjectNode manage(String op, JsonNode args, ObjectNode r) {
        return switch (op) {
            case "stop" -> {
                String res = ModelServer.stop();
                if (res.startsWith("!")) throw ProtocolError.invalidArgs(res.substring(1));
                Pages.DRIVE_UP.forget();
                r.put("stopped", true).put("note", res);
                yield r;
            }
            case "uninstall" -> {
                String res = ModelServer.uninstall(args.path("force").asBoolean(false));
                if (res.startsWith("!")) throw ProtocolError.invalidArgs(res.substring(1));
                Pages.DRIVE_UP.forget();
                r.put("uninstalled", true).put("note", res);
                yield r;
            }
            case "prune" -> {
                boolean yes = args.path("yes").asBoolean(false);
                StringBuilder lines = new StringBuilder();
                PrintStream out = lineStream(line -> { if (!line.isBlank()) lines.append(line.strip()).append('\n'); });
                String res = ModelServer.prune(yes, out);
                out.flush();
                if (res.startsWith("!")) throw ProtocolError.invalidArgs(res.substring(1));
                r.put("deleted", yes).put("note", (lines.isEmpty() ? "" : lines.toString().strip() + "\n") + res);
                yield r;
            }
            default -> throw ProtocolError.invalidArgs("unknown model server op: " + op);
        };
    }

    /** In-memory PrintStream forwarding each completed line to {@code onLine}. */
    private static PrintStream lineStream(Consumer<String> onLine) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        OutputStream raw = new OutputStream() {
            @Override public void write(int b) {
                if (b == '\n') { onLine.accept(buf.toString(StandardCharsets.UTF_8)); buf.reset(); }
                else if (b != '\r') buf.write(b);
            }
            @Override public void flush() {
                if (buf.size() > 0) { onLine.accept(buf.toString(StandardCharsets.UTF_8)); buf.reset(); }
            }
        };
        return new PrintStream(raw, true, StandardCharsets.UTF_8);
    }
}
