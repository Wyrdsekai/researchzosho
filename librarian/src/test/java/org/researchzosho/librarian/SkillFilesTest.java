package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The skill that tells an assistant when to use the tools made for it, and the plugin that carries it (2026-12-05). The skill is a
 * file an assistant loads, in the Agent Skills format; nothing in the program reads it, so nothing but this test keeps it true: its
 * name and description within the format's limits, every tool it names a tool of the assistants' address and every tool of that
 * address named, the plugin's files where an assistant's installer looks for them, and the plugin's version the release's.
 */
class SkillFilesTest {
    private static final ObjectMapper M = new ObjectMapper();

    /** The repository's root, from wherever the test task runs. */
    static Path root() {
        for (Path c : new Path[]{Path.of(""), Path.of("..")}) if (Files.isRegularFile(c.resolve("plugins/researchzosho/skills/researchzosho/SKILL.md"))) return c;
        throw new AssertionError("plugins/researchzosho/skills/researchzosho/SKILL.md not found from " + Path.of("").toAbsolutePath());
    }

    static String read(String path) throws IOException { return Files.readString(root().resolve(path), StandardCharsets.UTF_8); }

    /** The skill's frontmatter: the lines between its first two "---" lines, as name: value. */
    static String field(String skill, String name) {
        assertTrue(skill.startsWith("---\n"), "the skill opens with its frontmatter");
        String front = skill.substring(4, skill.indexOf("\n---\n", 4));
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(name) + ": (.*)$").matcher(front);
        return m.find() ? m.group(1).strip() : null;
    }

    @Test
    void theSkillIsWithinTheFormatsLimits() throws IOException {
        String skill = read("plugins/researchzosho/skills/researchzosho/SKILL.md");
        String name = field(skill, "name"), description = field(skill, "description");
        assertEquals("researchzosho", name, "the name is the folder's name");
        assertTrue(name.matches("[a-z0-9]+(-[a-z0-9]+)*") && name.length() <= 64, "lower-case letters, digits and single hyphens, 64 at most: " + name);
        assertTrue(description != null && !description.isBlank() && description.length() <= 1024, "a description of 1 to 1024 characters: " + (description == null ? 0 : description.length()));
        assertFalse(description.contains("<") || description.contains(">"), "no tags in the description");
        assertTrue(description.contains("Use it when"), "the description says when to use it, which is what an assistant chooses by");
        assertTrue(skill.lines().count() < 500, "under 500 lines, as the format asks");
        String compatibility = field(skill, "compatibility");
        assertTrue(compatibility == null || compatibility.length() <= 500, "compatibility of 500 characters at most");
    }

    @Test
    void theSkillNamesTheToolsOfTheAssistantsAddressAndNoOther() throws IOException {
        String skill = read("plugins/researchzosho/skills/researchzosho/SKILL.md");
        Set<String> named = new LinkedHashSet<>();
        Matcher m = Pattern.compile("\\blibrary_[a-z_]+\\b").matcher(skill);
        while (m.find()) named.add(m.group());
        List<String> own = AgentTools.UNSET;
        List<String> strangers = new ArrayList<>(named); strangers.removeAll(own);
        assertEquals(List.of(), strangers, "the skill names a tool the assistants' address does not offer");
        List<String> missing = new ArrayList<>(own); missing.removeAll(named);
        assertEquals(List.of(), missing, "a tool of the assistants' address the skill says nothing of");
        String description = field(skill, "description");
        for (String tool : own) assertTrue(description.contains(tool), "the description lists the tools it needs: " + tool);
    }

    @Test
    void thePluginCarriesTheSkillAndNamesThisVersion() throws IOException {
        JsonNode market = M.readTree(read(".claude-plugin/marketplace.json"));
        assertEquals("researchzosho", market.path("name").asText());
        assertFalse(market.path("description").asText().isBlank());
        assertEquals(1, market.path("plugins").size());
        JsonNode listed = market.path("plugins").get(0);
        assertEquals("researchzosho", listed.path("name").asText());
        assertEquals("./plugins/researchzosho", listed.path("source").asText(), "where the plugin's folder is, from the repository's root");
        JsonNode plugin = M.readTree(read("plugins/researchzosho/.claude-plugin/plugin.json"));
        assertEquals("researchzosho", plugin.path("name").asText());
        Matcher v = Pattern.compile("(?m)^ *version = \"(.*)\"").matcher(read("build.gradle.kts"));
        assertTrue(v.find(), "the build names its version");
        assertEquals(v.group(1).replace("-SNAPSHOT", ""), plugin.path("version").asText(), "the plugin's version is the release's: they move together (scripts/release-build.sh holds it too)");
        for (JsonNode host : plugin.path("network").path("hosts")) assertTrue(host.asText().matches("[a-z0-9.-]+"), "a host by its name, no pattern for every host: " + host);
        JsonNode servers = M.readTree(read("plugins/researchzosho/.mcp.json")).path("mcpServers");
        assertEquals(List.of("npx", "-y", "@wyrdsekai/researchzosho-mcp"), launch(servers.path("researchzosho")), "the plugin starts a library on the person's own computer through the published launcher");
        assertEquals(M.readTree(read("npm/package.json")).path("name").asText(), "@wyrdsekai/researchzosho-mcp");
        String readme = read("plugins/researchzosho/README.md");
        assertTrue(readme.contains("/plugin install researchzosho --marketplace Wyrdsekai/researchzosho"), "the README gives the line that installs it");
        assertTrue(Arrays.equals(Files.readAllBytes(ContainerSettingsTest.repo("docs/public/brand/icon-512.png")), Files.readAllBytes(root().resolve("plugins/researchzosho/.claude-plugin/icon.png"))), "the plugin's icon is the brand's");
    }

    private static List<String> launch(JsonNode server) {
        List<String> out = new ArrayList<>();
        out.add(server.path("command").asText());
        server.path("args").forEach(a -> out.add(a.asText()));
        return out;
    }
}
