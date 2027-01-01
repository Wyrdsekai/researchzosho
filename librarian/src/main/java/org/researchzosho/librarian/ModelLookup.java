package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.aws.Bedrock;
import org.researchzosho.drive.openai.OpenAI;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.Outbound;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Live lookup of models available to configure or install (single-user libraries): measured local rows sized against this machine's GPU
 * and RAM, running local servers on the usual ports, hosted provider catalogs (OpenRouter's public list with prices, Anthropic, OpenAI,
 * Amazon Bedrock, Gemini, Nebius, Hugging Face Inference, DeepSeek, Moonshot, or any OpenAI-style server URL), and Hugging Face Hub GGUF
 * repositories and files with their commit revision and LFS SHA-256.
 *
 * <p>Every network and local-port call sits behind a static seam disabled during the test suite ({@code -Dresearchzosho.model_lookup=off},
 * {@code -Dresearchzosho.pricelist=off}) so tests stay hermetic and stand in their own answers.
 */
final class ModelLookup {

    private ModelLookup() { }

    private static final ObjectMapper M = new ObjectMapper();
    private static final Pattern HF_REPO = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,95}/[A-Za-z0-9][A-Za-z0-9_.-]{0,95}$");
    private static final Pattern SHA40 = Pattern.compile("^[0-9a-fA-F]{40}$");
    private static final Pattern SHA64 = Pattern.compile("^[0-9a-fA-F]{64}$");

    /** One pinned Hugging Face GGUF file resolved from the Hub API. */
    record HfFile(String repo, String revision, String file, long bytes, String sha256) {
        String url() { return ModelServer.fileUrl(repo, revision, file); }
    }

    /** Server probe for OpenAI-style /v1/models and hello checks; tests replace with a stand-in. */
    static volatile Setup.Probe PROBE = Setup.liveProbe();

    /** Local port scan returning [address, comma-separated models, firstModel]; off during the test suite unless stood in. */
    static volatile Function<String, List<String[]>> LOCAL_SCAN =
            "off".equals(System.getProperty("researchzosho.model_lookup")) ? d -> List.of() : ModelLookup::scanLocal;

    /** Hugging Face Hub API fetcher returning the JSON response body or null; off during the test suite unless stood in. */
    static volatile Function<String, String> HF_FETCH =
            "off".equals(System.getProperty("researchzosho.model_lookup")) ? u -> null : ModelLookup::fetchHf;

    /** Provider-specific model list seams for tests. */
    static volatile Function<String, List<Anthropic.Model>> ANTHROPIC_MODELS = key -> new Anthropic(Anthropic.BASE, key).models();
    static volatile Function<String, List<String>> OPENAI_MODELS = key -> new OpenAI(OpenAI.BASE, key).models();
    static volatile Function<String, List<Bedrock.Model>> BEDROCK_MODELS = drive -> new Bedrock(Bedrock.settings(drive, Config::get, System.getenv())).models();

    /** Look up available models for {@code drive} (blank or {@code local}, {@code gguf}, a Hugging Face {@code owner/repo}, a host word, {@code bedrock[:region]}, or an http(s) URL). */
    static ObjectNode lookup(String drive, String query, int limit, ObjectNode r) {
        String d = drive == null ? "" : drive.strip();
        String q = query == null ? "" : query.strip();
        int cap = Math.max(1, Math.min(limit <= 0 ? 25 : limit, 100));
        String dl = d.toLowerCase(Locale.ROOT);
        if (dl.isEmpty() || dl.equals("local") || dl.equals("here") || dl.equals("machine")) return lookupLocal(q, cap, r);
        if (dl.equals("gguf") || dl.equals("hf-gguf") || dl.equals("huggingface-gguf") || HF_REPO.matcher(d).matches()) {
            return lookupHf(HF_REPO.matcher(d).matches() ? d : "", q, cap, r);
        }
        if (Bedrock.is(d) || dl.equals("bedrock")) return lookupBedrock(d, q, cap, r);
        if (dl.equals("openrouter") || DriveClient.hostIs(DriveClient.hostOf(d), PriceList.HOST)) return lookupOpenRouter(q, cap, r);
        if (dl.equals("anthropic") || dl.equals("claude") || Anthropic.is(d)) return lookupAnthropic(q, cap, r);
        if (dl.equals("openai") || OpenAI.is(d)) return lookupOpenAI(q, cap, r);
        return lookupServer(d, q, cap, r);
    }

    /** Local machine lookup: GPU/RAM fit for all measured ModelServer rows, currently installed model, answering local servers, and optional HF GGUF search when {@code query} is given. */
    private static ObjectNode lookupLocal(String query, int cap, ObjectNode r) {
        r.put("mode", "local");
        ModelServer.Fit suggested = safeSuggested(null);
        String recommended = suggested == null ? "" : ModelServer.baseRow(suggested.row().name()).name();
        String installed = installedName();
        boolean serverUp = ModelServer.health.test(ModelServer.URL);
        r.put("installed_model", installed);
        r.put("local_server_running", serverUp);
        r.put("local_server_url", ModelServer.URL);
        String unsupported = ModelServer.unsupported();
        if (unsupported != null) r.put("install_note", unsupported);
        else if (!Helpers.localAllowed()) r.put("install_note", Helpers.localRefusedSaid("a model server"));
        double ram = ModelServer.ramGb();
        double vram = safeVram();
        if (vram > 0) r.put("vram_gb", round1(vram));
        if (ram > 0) r.put("ram_gb", round1(ram));

        ArrayNode rows = r.putArray("installable");
        List<String> fitsNames = new ArrayList<>();
        Path modelsDir = ModelServer.modelsDir();
        for (ModelServer.Row base : ModelServer.ROWS) {
            String[] seen = Models.SEEN.getOrDefault(base.name(), new String[]{base.name(), ""});
            if (!matches(query, base.name(), seen[0], seen[1], base.file(), base.hf())) continue;
            ModelServer.Fit fit = unsupported == null ? safeSuggested(base) : null;
            ObjectNode o = rows.addObject();
            o.put("name", base.name());
            o.put("title", seen[0]);
            o.put("note", seen[1]);
            o.put("file", base.file());
            o.put("repo", base.hf());
            o.put("measured", true);
            long totalBytes = base.bytes() + (ModelServer.VISION.containsKey(base.name()) ? ModelServer.VISION.get(base.name()).bytes() : 0L);
            o.put("download_gb", round1(totalBytes / 1e9));
            o.put("fits", fit != null);
            o.put("recommended", base.name().equals(recommended));
            o.put("installed", base.name().equals(installed));
            o.put("on_disk", Files.isRegularFile(modelsDir.resolve(base.file())));
            if (fit != null) {
                o.put("slots", fit.row().parallel());
                o.put("ctx", fit.row().ctx());
                o.put("embeds", fit.embeds());
                o.put("pictures", ModelServer.VISION.containsKey(base.name()));
                o.put("pictures_on_card", fit.picturesOnCard());
                fitsNames.add(base.name() + (base.name().equals(recommended) ? " (recommended)" : ""));
            } else {
                o.put("why_not", unsupported != null ? unsupported : safeNoneFits(base));
            }
        }

        // Running local OpenAI-compatible servers (llama.cpp, llama-swap, Ollama, LM Studio, vLLM)
        ArrayNode servers = r.putArray("servers");
        List<String[]> found = LOCAL_SCAN.apply(Config.get("RESEARCHZOSHO_DRIVE", ""));
        if (found != null) {
            for (String[] row : found) {
                if (row == null || row.length < 2) continue;
                ObjectNode s = servers.addObject();
                s.put("drive", row[0]);
                ArrayNode ms = s.putArray("models");
                for (String id : row[1].split(",")) {
                    String m = id.strip();
                    if (!m.isEmpty() && !m.equals("…") && matches(query, m, row[0])) ms.add(m);
                }
            }
        }

        // If the user searched for a specific model name, also check Hugging Face Hub GGUF repos/files
        if (!query.isEmpty()) {
            if (HF_REPO.matcher(query).matches()) {
                ObjectNode hf = lookupHf(query, "", cap, M.createObjectNode());
                if (hf.has("files")) r.set("huggingface_files", hf.get("files"));
                if (hf.has("revision")) r.put("huggingface_revision", hf.path("revision").asText());
            } else {
                ObjectNode hf = lookupHf("", query, Math.min(cap, 10), M.createObjectNode());
                if (hf.has("repos") && !hf.path("repos").isEmpty()) r.set("huggingface_repos", hf.get("repos"));
            }
        }

        StringBuilder sum = new StringBuilder();
        if (!installed.isEmpty()) sum.append("Installed locally: ").append(installed).append(serverUp ? " (answering at " + ModelServer.URL + "). " : " (stopped). ");
        if (!fitsNames.isEmpty()) sum.append("Measured models that fit this machine: ").append(String.join(", ", fitsNames)).append(". ");
        else if (unsupported != null) sum.append("Local install unavailable here: ").append(unsupported).append(". ");
        else sum.append("No measured local model fits this machine's GPU/RAM; a hosted model or remote server is the better choice. ");
        if (!servers.isEmpty()) sum.append(servers.size()).append(servers.size() == 1 ? " local model server answers now." : " local model servers answer now.");
        r.put("summary", sum.toString().strip());
        return r;
    }

    /** Hugging Face Hub GGUF search (by query) or file listing (for an {@code owner/repo}). */
    private static ObjectNode lookupHf(String repo, String query, int cap, ObjectNode r) {
        r.put("mode", "gguf");
        String targetRepo = !repo.isEmpty() ? repo : (HF_REPO.matcher(query).matches() ? query : "");
        String filter = !repo.isEmpty() ? query : "";
        if (!targetRepo.isEmpty()) {
            r.put("repo", targetRepo);
            String body = HF_FETCH.apply(ModelServer.HUGGING_FACE + "/api/models/" + targetRepo + "?blobs=true");
            if (body == null) {
                r.put("summary", "Could not read Hugging Face repository " + targetRepo + " now.");
                return r;
            }
            try {
                JsonNode root = M.readTree(body);
                String sha = root.path("sha").asText("").strip();
                if (!sha.isEmpty()) r.put("revision", sha);
                ArrayNode files = r.putArray("files");
                int total = 0;
                for (JsonNode sib : root.path("siblings")) {
                    String fn = sib.path("rfilename").asText("").strip();
                    if (!fn.toLowerCase(Locale.ROOT).endsWith(".gguf")) continue;
                    if (fn.toLowerCase(Locale.ROOT).contains("mmproj")) continue;
                    if (!matches(filter, fn)) continue;
                    total++;
                    if (files.size() >= cap) continue;
                    long bytes = sib.path("size").asLong(sib.path("lfs").path("size").asLong(0));
                    String sha256 = sib.path("lfs").path("oid").asText("").strip();
                    ObjectNode f = files.addObject();
                    f.put("file", fn);
                    f.put("repo", targetRepo);
                    if (!sha.isEmpty()) f.put("revision", sha);
                    if (bytes > 0) { f.put("bytes", bytes); f.put("download_gb", round1(bytes / 1e9)); }
                    if (SHA64.matcher(sha256).matches()) f.put("sha256", sha256);
                    f.put("measured", false);
                }
                r.put("total", total);
                r.put("summary", total == 0 ? "No .gguf files matched in " + targetRepo + "."
                        : total + " GGUF file" + (total == 1 ? "" : "s") + " in " + targetRepo + (sha.isEmpty() ? "" : " (revision " + sha.substring(0, Math.min(8, sha.length())) + ")")
                        + ". These are unmeasured by ResearchZosho; install with hf_repo and hf_file.");
            } catch (Exception e) {
                r.put("summary", "Could not read files of " + targetRepo + ": " + e.getMessage());
            }
            return r;
        }
        String url = ModelServer.HUGGING_FACE + "/api/models?filter=gguf&sort=downloads&direction=-1&limit=" + cap
                + (query.isEmpty() ? "" : "&search=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
        String body = HF_FETCH.apply(url);
        if (body == null) {
            r.put("summary", "Could not search Hugging Face for GGUF models now.");
            return r;
        }
        try {
            JsonNode arr = M.readTree(body);
            ArrayNode repos = r.putArray("repos");
            for (JsonNode m : arr) {
                String id = m.path("id").asText("").strip();
                if (!HF_REPO.matcher(id).matches()) continue;
                ObjectNode o = repos.addObject();
                o.put("repo", id);
                if (m.has("downloads")) o.put("downloads", m.path("downloads").asLong());
                if (m.has("likes")) o.put("likes", m.path("likes").asLong());
                o.put("measured", false);
            }
            r.put("total", repos.size());
            r.put("summary", repos.isEmpty() ? "No GGUF repositories on Hugging Face matched \"" + query + "\"."
                    : "Found " + repos.size() + " GGUF repositor" + (repos.size() == 1 ? "y" : "ies") + " on Hugging Face. Look up one by its repo name (drive=\"owner/repo\") to see its .gguf files and sizes.");
        } catch (Exception e) {
            r.put("summary", "Could not parse Hugging Face search results: " + e.getMessage());
        }
        return r;
    }

    /** Resolve one exact GGUF file in a Hugging Face repo to its pinned commit SHA, byte size, and LFS SHA-256. */
    static HfFile resolveHfFile(String repo, String file) throws IOException {
        String rp = repo == null ? "" : repo.strip(), fn = file == null ? "" : file.strip();
        if (!HF_REPO.matcher(rp).matches()) throw new IllegalArgumentException("hf_repo must be owner/name, for example unsloth/Qwen3.5-9B-GGUF.");
        if (fn.isEmpty() || fn.contains("..") || fn.startsWith("/") || !fn.toLowerCase(Locale.ROOT).endsWith(".gguf"))
            throw new IllegalArgumentException("hf_file must be a .gguf file name inside " + rp + ".");
        String body = HF_FETCH.apply(ModelServer.HUGGING_FACE + "/api/models/" + rp + "?blobs=true");
        if (body == null) throw new IOException("Could not reach Hugging Face to resolve " + rp + "/" + fn + ".");
        JsonNode root = M.readTree(body);
        String sha = root.path("sha").asText("").strip();
        if (!SHA40.matcher(sha).matches()) throw new IOException("Hugging Face did not return a commit revision for " + rp + ".");
        for (JsonNode sib : root.path("siblings")) {
            if (!fn.equals(sib.path("rfilename").asText("").strip())) continue;
            long bytes = sib.path("size").asLong(sib.path("lfs").path("size").asLong(0));
            String sha256 = sib.path("lfs").path("oid").asText("").strip();
            if (!SHA64.matcher(sha256).matches() || bytes <= 0)
                throw new IOException("Hugging Face did not report a SHA-256 checksum and byte size for " + fn + " in " + rp + "; refusing an unchecked download.");
            return new HfFile(rp, sha, fn, bytes, sha256);
        }
        throw new IllegalArgumentException("No file named " + fn + " exists in " + rp + ".");
    }

    private static ObjectNode lookupOpenRouter(String query, int cap, ObjectNode r) {
        String base = ModelEntries.knownHost("openrouter");
        r.put("mode", "hosted").put("host", PriceList.HOST).put("drive", base);
        boolean keyed = DriveClient.hostKey(PriceList.HOST) != null;
        r.put("key", keyed ? "kept" : "missing");
        PriceList.Catalog cat = PriceList.catalog(query, cap);
        ArrayNode ms = r.putArray("models");
        for (PriceList.Entry e : cat.models()) {
            ObjectNode o = ms.addObject();
            o.put("id", e.id());
            if (!e.name().isEmpty()) o.put("name", e.name());
            if (e.context() > 0) o.put("context", e.context());
            if (e.prices() != null) o.put("prices", pricesText(e.prices()));
            o.put("sees", e.sees());
        }
        r.put("total", cat.total());
        if (!cat.ok()) {
            r.put("summary", cat.why() + (keyed ? "" : " No key is kept for " + PriceList.HOST + " yet."));
            return r;
        }
        StringBuilder sum = new StringBuilder();
        sum.append(cat.total()).append(" model").append(cat.total() == 1 ? "" : "s").append(" on ").append(PriceList.HOST);
        if (!query.isEmpty()) sum.append(" matching \"").append(query).append("\"");
        if (cat.total() > ms.size()) sum.append(" (showing ").append(ms.size()).append("; narrow with query)");
        sum.append(". ").append(keyed ? "A key for openrouter.ai is kept." : "No key is kept for openrouter.ai yet (set one with /model key openrouter <key> or on Settings).");
        r.put("summary", sum.toString());
        return r;
    }

    private static ObjectNode lookupAnthropic(String query, int cap, ObjectNode r) {
        r.put("mode", "hosted").put("host", "api.anthropic.com").put("drive", Anthropic.BASE);
        String key = DriveClient.hostKey("api.anthropic.com");
        if (key == null) key = Config.get("RESEARCHZOSHO_API_KEY");
        r.put("key", key != null ? "kept" : "missing");
        ArrayNode ms = r.putArray("models");
        if (key == null) {
            r.put("total", 0);
            r.put("summary", "No key is kept for api.anthropic.com, so its live model list cannot be fetched yet. Keep one with /model key anthropic <key> (from console.anthropic.com) or on the Settings page.");
            return r;
        }
        try {
            List<Anthropic.Model> all = ANTHROPIC_MODELS.apply(key);
            int total = 0;
            for (Anthropic.Model m : all) {
                if (!matches(query, m.id(), m.name())) continue;
                total++;
                if (ms.size() >= cap) continue;
                ObjectNode o = ms.addObject();
                o.put("id", m.id());
                if (!m.name().isEmpty()) o.put("name", m.name());
                if (m.contextWindow() > 0) o.put("context", m.contextWindow());
                if (m.maxOutput() > 0) o.put("max_output", m.maxOutput());
            }
            r.put("total", total);
            r.put("summary", total + " Anthropic model" + (total == 1 ? "" : "s") + (query.isEmpty() ? "" : " matching \"" + query + "\"") + (total > ms.size() ? " (showing " + ms.size() + ")" : "") + ".");
        } catch (RuntimeException e) {
            r.put("total", 0);
            r.put("summary", "Could not read Anthropic's model list: " + e.getMessage());
        }
        return r;
    }

    private static ObjectNode lookupOpenAI(String query, int cap, ObjectNode r) {
        r.put("mode", "hosted").put("host", "api.openai.com").put("drive", OpenAI.BASE);
        String key = DriveClient.hostKey("api.openai.com");
        if (key == null) key = Config.get("RESEARCHZOSHO_API_KEY");
        r.put("key", key != null ? "kept" : "missing");
        ArrayNode ms = r.putArray("models");
        if (key == null) {
            r.put("total", 0);
            r.put("summary", "No key is kept for api.openai.com, so its live model list cannot be fetched yet. Keep one with /model key openai <key> (from platform.openai.com/api-keys) or on the Settings page.");
            return r;
        }
        try {
            List<String> all = OPENAI_MODELS.apply(key);
            int total = 0;
            for (String id : all) {
                if (!matches(query, id)) continue;
                total++;
                if (ms.size() >= cap) continue;
                ms.addObject().put("id", id);
            }
            r.put("total", total);
            r.put("summary", total + " OpenAI model" + (total == 1 ? "" : "s") + (query.isEmpty() ? "" : " matching \"" + query + "\"") + (total > ms.size() ? " (showing " + ms.size() + ")" : "") + ".");
        } catch (RuntimeException e) {
            r.put("total", 0);
            r.put("summary", "Could not read OpenAI's model list: " + e.getMessage());
        }
        return r;
    }

    private static ObjectNode lookupBedrock(String drive, String query, int cap, ObjectNode r) {
        r.put("mode", "hosted").put("host", "bedrock").put("drive", drive.toLowerCase(Locale.ROOT)).put("key", "not needed");
        ArrayNode ms = r.putArray("models");
        try {
            List<Bedrock.Model> all = BEDROCK_MODELS.apply(drive);
            int total = 0;
            for (Bedrock.Model m : all) {
                if (!matches(query, m.id(), m.name(), m.provider())) continue;
                total++;
                if (ms.size() >= cap) continue;
                ObjectNode o = ms.addObject();
                o.put("id", m.id()).put("name", m.name()).put("provider", m.provider()).put("sees", m.readsPictures()).put("embeds", m.embeds()).put("profile", m.profile());
                if (m.throughProfileOnly()) o.put("through_profile_only", true);
            }
            r.put("total", total);
            r.put("summary", total + " Amazon Bedrock model" + (total == 1 ? "" : "s") + (query.isEmpty() ? "" : " matching \"" + query + "\"") + (total > ms.size() ? " (showing " + ms.size() + ")" : "") + ".");
        } catch (RuntimeException e) {
            r.put("total", 0);
            r.put("summary", e.getMessage());
        }
        return r;
    }

    private static ObjectNode lookupServer(String drive, String query, int cap, ObjectNode r) {
        String address = ModelEntries.hostAddress(drive);
        if (!address.matches("^https?://\\S+$")) {
            throw new IllegalArgumentException("drive must be local, gguf, owner/repo, bedrock[:region], a host word (openrouter, anthropic, openai, gemini, nebius, huggingface, deepseek, moonshot), or an http(s):// address.");
        }
        String base = Config.driveBase(address);
        String host = DriveClient.hostOf(base);
        boolean hosted = DriveClient.hostedApi(base);
        String key = hosted ? DriveClient.keyFor(base) : null;
        r.put("mode", hosted ? "hosted" : "server").put("drive", base).put("host", host == null ? base : host)
         .put("key", !hosted ? "not needed" : key != null ? "kept" : "missing");
        ArrayNode ms = r.putArray("models");
        List<String> ids = PROBE.models(base, key);
        if (ids == null) {
            r.put("total", 0);
            r.put("summary", "No model list answered at " + base + (hosted && key == null ? " (no key is kept for " + host + "; set one with /model key " + ModelEntries.hostWord(host) + " <key>)." : "."));
            return r;
        }
        int total = 0;
        for (String id : ids) {
            if (!matches(query, id)) continue;
            total++;
            if (ms.size() >= cap) continue;
            ms.addObject().put("id", id);
        }
        r.put("total", total);
        r.put("summary", total + " model" + (total == 1 ? "" : "s") + " at " + base + (query.isEmpty() ? "" : " matching \"" + query + "\"") + (total > ms.size() ? " (showing " + ms.size() + ")" : "") + ".");
        return r;
    }

    /** Human-readable formatting of a lookup response for CLI and chat slash commands. */
    static String format(JsonNode r) {
        StringBuilder b = new StringBuilder();
        String summary = r.path("summary").asText("");
        if (!summary.isEmpty()) b.append(summary);
        String mode = r.path("mode").asText("");
        if ("local".equals(mode)) {
            if (r.has("installable") && !r.path("installable").isEmpty()) {
                b.append("\n\nMeasured local models:");
                for (JsonNode m : r.path("installable")) {
                    b.append("\n- ").append(m.path("name").asText()).append(" (").append(m.path("title").asText()).append(", ~").append(m.path("download_gb").asText()).append(" GB)");
                    if (m.path("installed").asBoolean()) b.append(" [installed]");
                    if (m.path("recommended").asBoolean()) b.append(" [recommended]");
                    if (m.path("fits").asBoolean()) {
                        b.append(" — fits (").append(m.path("slots").asInt()).append(" slot").append(m.path("slots").asInt() == 1 ? "" : "s")
                         .append(", ctx ").append(m.path("ctx").asInt()).append(m.path("pictures").asBoolean() ? ", sees pictures" : "").append(")");
                    } else b.append(" — does not fit: ").append(m.path("why_not").asText());
                }
            }
            if (r.has("servers") && !r.path("servers").isEmpty()) {
                b.append("\n\nAnswering local servers:");
                for (JsonNode s : r.path("servers")) {
                    List<String> ids = new ArrayList<>();
                    for (JsonNode id : s.path("models")) ids.add(id.asText());
                    b.append("\n- ").append(s.path("drive").asText()).append(ids.isEmpty() ? " (no models listed)" : ": " + String.join(", ", ids));
                }
            }
            if (r.has("huggingface_repos") && !r.path("huggingface_repos").isEmpty()) {
                b.append("\n\nHugging Face GGUF repositories (unmeasured):");
                for (JsonNode repo : r.path("huggingface_repos")) b.append("\n- ").append(repo.path("repo").asText());
            }
            if (r.has("huggingface_files") && !r.path("huggingface_files").isEmpty()) {
                b.append("\n\nHugging Face GGUF files (unmeasured):");
                for (JsonNode f : r.path("huggingface_files")) b.append("\n- ").append(f.path("file").asText()).append(" (~").append(f.path("download_gb").asText()).append(" GB)");
            }
        } else if ("gguf".equals(mode)) {
            for (JsonNode f : r.path("files")) b.append("\n- ").append(f.path("file").asText()).append(f.has("download_gb") ? " (~" + f.path("download_gb").asText() + " GB)" : "");
            for (JsonNode repo : r.path("repos")) b.append("\n- ").append(repo.path("repo").asText()).append(repo.has("downloads") ? " (" + repo.path("downloads").asLong() + " downloads)" : "");
        } else {
            for (JsonNode m : r.path("models")) {
                b.append("\n- ").append(m.path("id").asText());
                if (!m.path("name").asText("").isEmpty() && !m.path("name").asText("").equals(m.path("id").asText())) b.append(" — ").append(m.path("name").asText());
                if (!m.path("prices").asText("").isEmpty()) b.append(" ($").append(m.path("prices").asText()).append(" / M)");
                if (m.path("sees").asBoolean(false)) b.append(" [vision]");
            }
        }
        return b.toString().strip();
    }

    static boolean matches(String query, String... fields) {
        if (query == null || query.isBlank()) return true;
        StringBuilder hay = new StringBuilder();
        for (String f : fields) if (f != null) hay.append(' ').append(f.toLowerCase(Locale.ROOT));
        String all = hay.toString();
        for (String w : query.strip().toLowerCase(Locale.ROOT).split("\\s+")) if (!w.isEmpty() && !all.contains(w)) return false;
        return true;
    }

    static String installedName() {
        Path dir = ModelServer.dir();
        if (!Files.exists(dir.resolve("plan.properties"))) return "";
        try { return ModelServer.readPlan(dir).getOrDefault("name", ""); } catch (IOException e) { return ""; }
    }

    private static ModelServer.Fit safeSuggested(ModelServer.Row only) {
        try { return ModelServer.suggested(only, "all"); } catch (RuntimeException e) { return null; }
    }

    private static String safeNoneFits(ModelServer.Row only) {
        try { return ModelServer.noneFitsSaid(only, "all"); } catch (RuntimeException e) { return "does not fit this machine"; }
    }

    private static double safeVram() {
        try { return Models.cardGb(); } catch (RuntimeException e) { return 0; }
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }

    private static String pricesText(double[] p) {
        return ModelEntries.Entry.trim(p[0]) + "/" + ModelEntries.Entry.trim(p[1]) + (p.length > 2 ? "/" + ModelEntries.Entry.trim(p[2]) : "");
    }

    private static List<String[]> scanLocal(String drive) {
        List<String[]> found = new ArrayList<>(Pages.localServers(drive));
        boolean hasProxy = found.stream().anyMatch(x -> ModelServer.URL.equals(Config.driveBase(x[0])));
        if (!hasProxy) {
            List<String> ids = PROBE.models(ModelServer.URL, null);
            if (ids != null) found.add(new String[]{ModelServer.URL, String.join(", ", ids), ids.isEmpty() ? "" : ids.get(0)});
        }
        return found;
    }

    private static String fetchHf(String url) {
        try {
            HttpClient http = Outbound.client(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build());
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                    .header("User-Agent", Fetch.USER_AGENT).header("Accept", "application/json");
            String token = DriveClient.hostKey("huggingface.co");
            if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
            HttpResponse<String> r = http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? r.body() : null;
        } catch (Exception e) { return null; }
    }
}
