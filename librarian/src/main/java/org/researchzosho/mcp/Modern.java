package org.researchzosho.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.librarian.ServedSkill;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * The rules of the MCP revision of 2026-07-28 that this server keeps beside the earlier ones (2026-12-05). That revision has no greeting
 * and no sessions: every request names its revision and the client's capabilities in its own {@code params._meta}, over HTTP also in
 * headers that must say what the body says, and every result says it is complete. A request of an earlier revision (one that opens with
 * {@code initialize}, or names no revision, or names an earlier one) is served as it always was ({@link #asks}). Over stdio there are
 * no headers: the body is all there is.
 */
public final class Modern {
    private Modern() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The revision served statelessly, and the earlier ones served after their greeting, newest first. */
    public static final String VERSION = "2026-07-28";
    public static final List<String> LEGACY = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    /** Every revision this server answers, as an error and server/discover name them. */
    public static final List<String> SUPPORTED = List.of(VERSION, "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");

    /** The keys of a request's and a result's {@code _meta}. */
    public static final String PROTOCOL = "io.modelcontextprotocol/protocolVersion", CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities",
            SERVER_INFO = "io.modelcontextprotocol/serverInfo";
    /** The headers a request over HTTP carries, which must say what its body says. */
    public static final String HEADER_VERSION = "MCP-Protocol-Version", HEADER_METHOD = "Mcp-Method", HEADER_NAME = "Mcp-Name";

    /** The revision's own error codes. */
    public static final int HEADER_MISMATCH = -32020, MISSING_CAPABILITY = -32021, UNSUPPORTED_VERSION = -32022;
    /** The methods of the revision this server has: the rest are methods it does not have, 404 over HTTP. The tasks extension's three since 2026-12-05. */
    static final Set<String> METHODS = Set.of("server/discover", "tools/list", "tools/call", "tasks/get", "tasks/update", "tasks/cancel");

    /** The methods of the skills extension, and the resources they need, while the skill is handed over (mcp_skill, on unless off). */
    static final Set<String> SKILL_METHODS = Set.of("skills/list", "skills/get", "resources/list", "resources/read", "resources/templates/list");

    /** Whether this server has {@code method} under the revision now: its own, and the skills' while the skill is on. */
    static boolean has(String method) { return METHODS.contains(method) || SKILL_METHODS.contains(method) && ServedSkill.on(); }

    /** The extensions this server serves, as server/discover declares them. */
    public static final String TASKS = "io.modelcontextprotocol/tasks";

    /** Whether a request declares the extension {@code id} in its own capabilities: every request says it again, and none is inferred from another. */
    public static boolean declares(JsonNode req, String id) {
        JsonNode ext = req.path("params").path("_meta").path(CLIENT_CAPABILITIES).path("extensions");
        return ext.isObject() && ext.path(id).isObject();
    }

    /** Whether a request's client can ask its person in a form (elicitation, its form mode: declared empty or with form). */
    public static boolean asksPerson(JsonNode req) {
        JsonNode e = req.path("params").path("_meta").path(CLIENT_CAPABILITIES).path("elicitation");
        return e.isObject() && (e.isEmpty() || e.path("form").isObject());
    }

    /** The data of a missing capability's error: the extension the request needs. */
    static ObjectNode required(String extension) {
        ObjectNode d = M.createObjectNode();
        d.putObject("requiredCapabilities").putObject("extensions").putObject(extension);
        return d;
    }

    /** How long a list of the tools, and the server's description of itself, may be kept by a client, in milliseconds. */
    public static final long LIST_TTL_MS = 60_000, DISCOVER_TTL_MS = 3_600_000;

    /** The version a greeting of an earlier revision is answered with: the client's own when it is one served, else the newest of those. */
    public static String greeting(String asked) { return asked != null && LEGACY.contains(asked) ? asked : LEGACY.get(0); }

    /** The revision a request names in its body, or null. */
    static String named(JsonNode req) {
        JsonNode v = req.path("params").path("_meta").get(PROTOCOL);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    /**
     * Whether a request is of the revision of 2026-07-28 (or of a later one, which is then refused with the versions served): it names a
     * revision in its {@code _meta}, or in the version header (HTTP; null over stdio), that is not an earlier one. A greeting is always of
     * an earlier revision, and so is a request that names none, or an earlier one: those are served as before.
     */
    public static boolean asks(JsonNode req, String header) {
        if (!req.isObject() || "initialize".equals(req.path("method").asText(""))) return false;
        JsonNode meta = req.path("params").path("_meta");
        if (meta.has(PROTOCOL)) { String v = named(req); return v == null || !LEGACY.contains(v); }
        return header != null && !header.isBlank() && !LEGACY.contains(header.strip());
    }

    /** Why a request's {@code _meta} is not whole (its revision and the client's capabilities are required), in a sentence; null when it is. */
    static String malformed(JsonNode req) {
        JsonNode meta = req.path("params").path("_meta");
        if (!meta.isObject()) return "The request's params._meta is missing: it names " + PROTOCOL + " and " + CLIENT_CAPABILITIES + ".";
        if (!meta.path(PROTOCOL).isTextual() || meta.path(PROTOCOL).asText().isBlank()) return "The request's params._meta names no " + PROTOCOL + ".";
        if (!meta.path(CLIENT_CAPABILITIES).isObject()) return "The request's params._meta names no " + CLIENT_CAPABILITIES + " (an object, empty when the client declares none).";
        return null;
    }

    /**
     * Why the headers of a request over HTTP do not say what its body says, in a sentence; null when they do. The version on every request,
     * the method on every request, and the name on a call of a tool, a read of a resource and a prompt asked for. A value that is not
     * plain ASCII comes as {@code =?base64?…?=}.
     */
    static String mismatch(JsonNode req, Function<String, String> header) {
        String version = header.apply(HEADER_VERSION), v = named(req);
        if (version == null) return "The request has no " + HEADER_VERSION + " header; it says " + v + ".";
        if (!decoded(version).equals(v)) return "The " + HEADER_VERSION + " header says " + decoded(version) + " and the request's _meta says " + v + ".";
        String method = req.path("method").asText(""), saidMethod = header.apply(HEADER_METHOD);
        if (saidMethod == null) return "The request has no " + HEADER_METHOD + " header; its method is " + method + ".";
        if (!decoded(saidMethod).equals(method)) return "The " + HEADER_METHOD + " header says " + decoded(saidMethod) + " and the request's method is " + method + ".";
        String name = switch (method) {
            case "tools/call", "prompts/get" -> req.path("params").path("name").asText(null);
            case "resources/read" -> req.path("params").path("uri").asText(null);
            case "tasks/get", "tasks/update", "tasks/cancel" -> req.path("params").path("taskId").asText(null);   // the tasks extension: the client MUST name the task (2026-12-05)
            default -> null;
        };
        // skills/get: the skill's address is taken when the header names it and held to the body, and not required (2026-12-05)
        if (method.equals("skills/get") && header.apply(HEADER_NAME) != null) name = req.path("params").path("uri").asText("");
        if (name == null) return null;
        String saidName = header.apply(HEADER_NAME);
        if (saidName == null) return "The request has no " + HEADER_NAME + " header; it names " + name + ".";
        if (!decoded(saidName).equals(name)) return "The " + HEADER_NAME + " header says " + decoded(saidName) + " and the request names " + name + ".";
        return null;
    }

    /** A header's value as the client meant it: one sent as {@code =?base64?…?=} decoded, any other as it is. */
    static String decoded(String value) {
        String v = value.strip();
        if (v.startsWith("=?base64?") && v.endsWith("?=") && v.length() >= 11) {
            try { return new String(Base64.getDecoder().decode(v.substring(9, v.length() - 2)), StandardCharsets.UTF_8); }
            catch (IllegalArgumentException e) { return v; }
        }
        return v;
    }

    /** The server's description of itself, as every result's {@code _meta} carries it. */
    static ObjectNode serverInfo() {
        ObjectNode info = M.createObjectNode();
        info.put("name", McpServer.SERVER_NAME);
        info.put("version", McpServer.SERVER_VERSION);
        return info;
    }

    /** A result of the revision: complete, with the server named in its {@code _meta}. */
    static ObjectNode complete(ObjectNode result) {
        result.put("resultType", "complete");
        ObjectNode meta = result.has("_meta") && result.get("_meta").isObject() ? (ObjectNode) result.get("_meta") : result.putObject("_meta");
        meta.set(SERVER_INFO, serverInfo());
        return result;
    }

    /** A result a client may keep for {@code ttlMs}: {@code shared} for every caller (public), or only for this caller's authorization (private). */
    static ObjectNode cacheable(ObjectNode result, long ttlMs, boolean shared) {
        result.put("ttlMs", ttlMs);
        result.put("cacheScope", shared ? "public" : "private");
        return result;
    }

    /** server/discover: the revisions served, what the server can do (tools alone), named in {@code _meta}; the same for every caller. */
    static ObjectNode discover() {
        ObjectNode r = M.createObjectNode();
        r.set("supportedVersions", M.valueToTree(SUPPORTED));
        ObjectNode caps = r.putObject("capabilities");
        caps.putObject("tools");
        if (ServedSkill.on()) caps.putObject("resources");   // the skill's file is a resource: the skills extension needs the capability (2026-12-05)
        ObjectNode extensions = caps.putObject("extensions");
        extensions.putObject(TASKS);   // a research run as a task, for a client that declares the extension on its request (2026-12-05)
        if (ServedSkill.on()) extensions.putObject(ServedSkill.EXTENSION);   // the skill handed over, no directory reads (2026-12-05)
        return cacheable(complete(r), DISCOVER_TTL_MS, true);
    }

    /** The data of an unsupported revision's error: the revisions served and the one asked for. */
    static ObjectNode unsupported(String requested) {
        ObjectNode d = M.createObjectNode();
        d.set("supported", M.valueToTree(SUPPORTED));
        d.put("requested", requested);
        return d;
    }
}
