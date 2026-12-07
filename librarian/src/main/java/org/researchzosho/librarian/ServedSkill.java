package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The skill that tells an assistant when to use which of the assistants' tools, handed over by the MCP server itself (the extension
 * {@code io.modelcontextprotocol/skills}, 2026-12-05). It is the skill of the plugin ({@code plugins/researchzosho/skills/researchzosho/SKILL.md}),
 * kept byte for byte among the program's own files, since a running program cannot read the repository; a test holds the two the same.
 * One skill, one file, the same for every caller: its manifest is the file's SHA-256 and size, read once from the bytes served. Under the
 * revision of 2026-07-28 the server's resources are this skill's files and nothing else; a client of an earlier revision is served the
 * library's resources as before. It is public text: a caller with no account is given it too.
 *
 * <p>It is handed over only at an address that offers every tool it names: an address whose list a setting changed so that one of them is
 * missing serves none, and status says so. The setting {@code mcp_skill} turns it off; it is on unless set off.
 */
public final class ServedSkill {
    private ServedSkill() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The extension's identifier. */
    public static final String EXTENSION = "io.modelcontextprotocol/skills";
    /** The setting that turns the skill off. */
    public static final String SETTING = "RESEARCHZOSHO_MCP_SKILL";
    /** The skill's name, its folder, and the address of its one file. */
    public static final String NAME = "researchzosho", URI = "skill://" + NAME + "/SKILL.md";
    /** Where the copy is kept among the program's files. */
    static final String RESOURCE = "skills/" + NAME + "/SKILL.md";
    /** How long a client may keep what it was told of the skill: an hour, the same for everyone. */
    public static final long TTL_MS = 3_600_000;

    private static final byte[] BYTES = load();

    private static byte[] load() {
        try (InputStream in = ServedSkill.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException("The skill's copy is missing from the program's files: " + RESOURCE);
            return in.readAllBytes();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** The bytes served, exactly as kept. */
    static byte[] bytes() { return BYTES.clone(); }

    /** The file as text: its bytes are UTF-8. */
    public static String text() { return new String(BYTES, StandardCharsets.UTF_8); }

    /** Whether the skill is handed over at all: the setting, read live, on unless off. */
    public static boolean on() { return Config.liveOn(SETTING, true); }

    /** {@code sha256:} and the 64 hex digits of the bytes served. */
    public static String digest() {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(BYTES)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static final Pattern FIELD = Pattern.compile("([a-z][a-z0-9-]*): (\\S.*)");

    /**
     * The frontmatter as the file says it, each field a string: the lines between its first two {@code ---} lines, each {@code key: value}
     * (ours are plain lines of that form, and a test holds the file to it).
     */
    public static ObjectNode frontmatter() {
        String t = text();
        if (!t.startsWith("---\n") || t.indexOf("\n---\n", 3) < 0) throw new IllegalStateException("The skill does not open with its frontmatter.");
        ObjectNode f = M.createObjectNode();
        for (String line : t.substring(4, t.indexOf("\n---\n", 3)).split("\n")) {
            Matcher m = FIELD.matcher(line);
            if (!m.matches()) throw new IllegalStateException("A line of the skill's frontmatter is not a plain key: value line: " + line);
            f.put(m.group(1), m.group(2).strip());
        }
        return f;
    }

    /** The tools the skill names, each once, in the order it first names them. */
    public static List<String> names() {
        Map<String, Boolean> seen = new LinkedHashMap<>();
        Matcher m = Pattern.compile("\\blibrary_[a-z_]+\\b").matcher(text());
        while (m.find()) seen.put(m.group(), Boolean.TRUE);
        return new ArrayList<>(seen.keySet());
    }

    /** The tools the skill names that {@code offered} does not hold: empty when it is handed over at an address that offers them. */
    public static List<String> missing(Collection<String> offered) {
        List<String> out = new ArrayList<>();
        for (String n : names()) if (!offered.contains(n)) out.add(n);
        return out;
    }

    /** The skill as skills/list and skills/get give it: its address, its frontmatter, and its one file with the file's digest and size. */
    public static ObjectNode entry() {
        ObjectNode s = M.createObjectNode();
        s.put("uri", URI);
        s.set("frontmatter", frontmatter());
        ObjectNode file = s.putArray("resources").addObject();
        file.put("uri", URI);
        file.put("digest", digest());
        file.put("size", BYTES.length);
        return s;
    }

    /** A request that names nothing this server serves, in the revision's words for one: -32602. */
    public static final class NotServed extends RuntimeException {
        NotServed(String message) { super(message); }
    }

    private static ObjectNode cacheable(ObjectNode r) { r.put("ttlMs", TTL_MS); r.put("cacheScope", "public"); return r; }

    /** One page: a cursor is one this server never gave. */
    private static void onePage(String cursor) { if (cursor != null && !cursor.isEmpty()) throw new NotServed("There is one page here; the cursor " + cursor + " is not one of this server's."); }

    /** skills/list: the skill, where it is {@code served}; none where it is not. */
    public static ObjectNode list(boolean served, String cursor) {
        onePage(cursor);
        ObjectNode r = M.createObjectNode();
        ArrayNode skills = r.putArray("skills");
        if (served) skills.add(entry());
        return cacheable(r);
    }

    /** skills/get: the skill at its address, where it is {@code served}; any other address, or none served, is {@link NotServed}. */
    public static ObjectNode get(String uri, boolean served) {
        if (!served || !URI.equals(uri)) throw new NotServed("No skill is served at " + uri + ".");
        ObjectNode r = M.createObjectNode();
        r.set("skill", entry());
        return cacheable(r);
    }

    /** resources/list under the revision of 2026-07-28: the skill's file, where it is {@code served}. */
    public static ObjectNode resources(boolean served, String cursor) {
        onePage(cursor);
        ObjectNode r = M.createObjectNode();
        ArrayNode list = r.putArray("resources");
        if (served) {
            ObjectNode f = frontmatter();
            ObjectNode file = list.addObject();
            file.put("uri", URI);
            file.put("name", f.path("name").asText());
            file.put("description", f.path("description").asText());
            file.put("mimeType", "text/markdown");
            file.put("size", BYTES.length);
        }
        return cacheable(r);
    }

    /** resources/templates/list under the revision of 2026-07-28: none. */
    public static ObjectNode templates(String cursor) {
        onePage(cursor);
        ObjectNode r = M.createObjectNode();
        r.putArray("resourceTemplates");
        return cacheable(r);
    }

    /** resources/read under the revision of 2026-07-28: the skill's file, byte for byte as UTF-8 text; anything else is {@link NotServed}. */
    public static ObjectNode read(String uri, boolean served) {
        if (!served || !URI.equals(uri)) throw new NotServed("No resource is served at " + uri + ".");
        ObjectNode r = M.createObjectNode();
        ObjectNode c = r.putArray("contents").addObject();
        c.put("uri", URI);
        c.put("mimeType", "text/markdown");
        c.put("text", text());
        return cacheable(r);
    }

    /** status's sentence beside the assistants' address: whether an assistant that connects is handed the skill, and if not, why. */
    static String statusLine() {
        if (!on()) return Pages.t("An assistant that connects is not handed the skill that says when to use each tool: mcp_skill is off.");
        List<String> missing = missing(AgentTools.tools());
        if (!missing.isEmpty()) return Pages.t("An assistant that connects at /mcp is not handed the skill that says when to use each tool: it names {0}, which /mcp does not offer (mcp_agent_tools). At /rpc it is handed over.", String.join(", ", missing));
        return Pages.t("An assistant that connects is handed the skill that says when to use each tool; mcp_skill off stops that.");
    }
}
