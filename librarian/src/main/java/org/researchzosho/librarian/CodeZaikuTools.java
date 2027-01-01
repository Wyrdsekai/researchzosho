package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.tools.Tool;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Read-only, $0 CodeZaiku architectural tools ({@code repo_map} and {@code repo_impact}) offered to research runs
 * alongside {@link CodeTool} when CodeZaiku is available on this machine. Strictly confined to the allowed repository
 * folder names passed to {@link CodeTool}; outputs are captured onto the shelves and fenced as untrusted data.
 */
final class CodeZaikuTools {
    private CodeZaikuTools() { }

    static final int SHOWN_CHARS = 12_000;

    static Path resolveRepoDir(Path reposRoot, List<String> allowed, String requested) {
        String name = requested == null ? "" : requested.strip();
        if (name.isEmpty()) {
            if (allowed.size() == 1) name = allowed.get(0);
            else return null;
        }
        String matched = null;
        for (String n : allowed) if (n.equalsIgnoreCase(name)) { matched = n; break; }
        if (matched == null) return null;
        Path dir = reposRoot.resolve(matched);
        return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) ? dir : null;
    }

    static String formatAndCapture(LibraryStore store, String label, String locator, String title, String text) {
        String clean = Untrusted.neutralise(text == null ? "" : text.strip());
        if (store != null && !clean.isBlank()) {
            RawCapture.capture(store, locator, clean, title, "codezaiku-map", "repos");
            GivenAddresses.fromTheLibrary(locator);
        }
        String shown = clean.length() <= SHOWN_CHARS ? clean
                : clean.substring(0, SHOWN_CHARS) + "\n[" + (clean.length() - SHOWN_CHARS) + " more characters kept under " + locator + "]";
        return "source: " + locator + " (CodeZaiku $0 architectural map)\n"
                + Fence.wrap(label, shown.isBlank() ? "(no output)" : shown) + "\n"
                + Fence.rule(label) + "\n"
                + "Cite structural findings as " + locator + " and verify implementation details at file and line level with read_code.";
    }

    /** {@code repo_map}: query CodeZaiku's $0 saved architectural map (parts, part, path, lens, search). */
    static final class MapTool implements Tool {
        private final LibraryStore store;
        private final Path repos;
        private final List<String> names;

        MapTool(LibraryStore store, List<String> names) {
            this.store = store;
            this.repos = store.rawDir().resolve("repos");
            this.names = List.copyOf(names);
        }

        @Override public String name() { return "repo_map"; }

        @Override public String description() {
            return "Query CodeZaiku's $0 architectural map of " + String.join(", ", names)
                    + ": module overview (parts), one module's details (part), dependency path between two modules (path), "
                    + "saved Focus Lens findings (lens), or BM25 search across architectural notes (search). Read-only.";
        }

        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode o = j.createObjectNode().put("type", "object");
            ObjectNode p = o.putObject("properties");
            p.putObject("repo").put("type", "string").put("description", "Repository name, one of: " + String.join(", ", names) + " (optional when only one is offered).");
            ObjectNode mode = p.putObject("mode").put("type", "string").put("description", "Query mode: parts (default) | part | path | lens | search.");
            ArrayNode e = mode.putArray("enum");
            for (String m : List.of("parts", "part", "path", "lens", "search")) e.add(m);
            p.putObject("query").put("type", "string").put("description", "Module name (for part), lens slug (for lens), or search terms (for search).");
            p.putObject("from").put("type", "string").put("description", "Source module name when mode=path.");
            p.putObject("to").put("type", "string").put("description", "Target module name when mode=path.");
            p.putObject("limit").put("type", "integer").put("description", "Maximum hits to return (default 8).");
            o.putArray("required");
            return o;
        }

        @Override public String execute(JsonNode args) throws Exception {
            Path dir = resolveRepoDir(repos, names, args.path("repo").asText(""));
            if (dir == null) return "ERROR: repo must be one of " + String.join(", ", names) + ".";
            String repoName = dir.getFileName().toString();
            String mode = args.path("mode").asText("parts").strip().toLowerCase(Locale.ROOT);
            if (!CodeZaiku.MAP_MODES.contains(mode)) return "ERROR: mode must be parts, part, path, lens or search.";
            String query = args.path("query").asText("").strip();
            String from = args.path("from").asText("").strip();
            String to = args.path("to").asText("").strip();
            int limit = Math.max(1, Math.min(50, args.path("limit").asInt(8)));
            if (mode.equals("path") && (from.isEmpty() || to.isEmpty())) return "ERROR: mode=path requires from and to module names.";
            if (mode.equals("search") && query.isEmpty()) return "ERROR: mode=search requires query.";
            try {
                String text = CodeZaiku.withPlainRepo(dir, plainDir ->
                        CodeZaiku.queryMapWithBootstrap(store, plainDir, mode, query, from, to, limit, () -> false));
                String locator = "codezaiku://map/" + repoName + "/" + mode + "-" + Conversations.hash8(mode + "|" + query + "|" + from + "|" + to + "|" + text);
                return formatAndCapture(store, "REPO MAP", locator, "CodeZaiku map (" + mode + "): " + repoName, text);
            } catch (Exception e) {
                return "ERROR: repo_map failed: " + e.getMessage();
            }
        }
    }

    /** {@code repo_impact}: check CodeZaiku's $0 blast radius, hidden co-change couplings, hotspots, and cycles. */
    static final class ImpactTool implements Tool {
        private final LibraryStore store;
        private final Path repos;
        private final List<String> names;

        ImpactTool(LibraryStore store, List<String> names) {
            this.store = store;
            this.repos = store.rawDir().resolve("repos");
            this.names = List.copyOf(names);
        }

        @Override public String name() { return "repo_impact"; }

        @Override public String description() {
            return "Check architectural blast radius, hidden co-change couplings, hotspot/cycle warnings, and related tests "
                    + "for a file or component in " + String.join(", ", names) + " using CodeZaiku's $0 saved map. Read-only.";
        }

        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode o = j.createObjectNode().put("type", "object");
            ObjectNode p = o.putObject("properties");
            p.putObject("repo").put("type", "string").put("description", "Repository name, one of: " + String.join(", ", names) + " (optional when only one is offered).");
            p.putObject("target").put("type", "string").put("description", "Relative file path or component name inside the repository.");
            o.putArray("required").add("target");
            return o;
        }

        @Override public String execute(JsonNode args) throws Exception {
            Path dir = resolveRepoDir(repos, names, args.path("repo").asText(""));
            if (dir == null) return "ERROR: repo must be one of " + String.join(", ", names) + ".";
            String repoName = dir.getFileName().toString();
            String target = args.path("target").asText("").strip();
            if (target.isEmpty() || target.startsWith("-")) return "ERROR: target must be a relative file path or component name inside " + repoName + ".";
            try {
                String text = CodeZaiku.withPlainRepo(dir, plainDir ->
                        CodeZaiku.impactWithBootstrap(store, plainDir, target, () -> false));
                String locator = "codezaiku://impact/" + repoName + "/" + Conversations.hash8(target + "|" + text);
                return formatAndCapture(store, "REPO IMPACT", locator, "CodeZaiku impact (" + target + "): " + repoName, text);
            } catch (Exception e) {
                return "ERROR: repo_impact failed: " + e.getMessage();
            }
        }
    }
}
