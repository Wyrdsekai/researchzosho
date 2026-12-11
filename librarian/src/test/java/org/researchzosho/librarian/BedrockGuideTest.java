package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Every researchzosho command the Bedrock guide gives, and every one `bedrock use` prints, is a command the program has; every `settings set` line of the service's sections is taken as printed. */
class BedrockGuideTest {

    static String guide() throws Exception {
        for (String c : new String[]{"../docs/public/BEDROCK.md", "docs/public/BEDROCK.md", "../docs/BEDROCK.md", "docs/BEDROCK.md"}) if (Files.exists(Path.of(c))) return Files.readString(Path.of(c));
        fail("BEDROCK.md not found from " + Path.of("").toAbsolutePath());
        return "";
    }

    /** The verbs the usage lists, one at the start of each of its lines. */
    static Set<String> verbs() {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = Pattern.compile("(?m)^ {2}([a-z][a-z-]*)").matcher(LibrarianCli.USAGE);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /** The researchzosho commands in a text that the program does not have: an unknown verb, or a service operation it does not do. */
    static List<String> missing(String text) {
        Set<String> verbs = verbs();
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("researchzosho ([a-z][a-z-]*)(?: ([a-z][a-z-]*))?").matcher(text);
        while (m.find()) {
            if (!verbs.contains(m.group(1))) out.add(m.group());
            else if (m.group(1).equals("service") && m.group(2) != null && !List.of("install", "uninstall", "status").contains(m.group(2))) out.add(m.group());
        }
        return out;
    }

    @Test
    void whatBedrockUseSaysGivesCommandsThatExist() {
        for (Service.Os os : Service.Os.values()) {
            String said = BedrockCli.used("us.anthropic.example-v1:0", "us-east-1", "", "amazon.titan-embed-text-v2:0", os);
            assertEquals(List.of(), missing(said), os + ": " + said);
            assertTrue(said.contains("researchzosho rebuild"), said);
        }
        assertTrue(BedrockCli.used("m", "us-east-1", "", null, Service.Os.linux).contains("systemctl --user restart " + Service.NAME));
        assertTrue(BedrockCli.used("m", "us-east-1", "", null, Service.Os.macos).contains("launchctl kickstart -k gui/"));
    }

    static String accounts() throws Exception {
        // docs/public in the private tree; docs in the public one, where the export puts it
        for (String c : new String[]{"../docs/public/ACCOUNTS.md", "docs/public/ACCOUNTS.md", "../docs/ACCOUNTS.md", "docs/ACCOUNTS.md"}) if (Files.exists(Path.of(c))) return Files.readString(Path.of(c));
        fail("ACCOUNTS.md not found from " + Path.of("").toAbsolutePath());
        return "";
    }

    /** The text from a heading to the next heading of its level or higher. */
    static String section(String text, String heading) {
        int at = text.indexOf("\n" + heading + "\n");
        assertTrue(at >= 0, heading + " is not in the page");
        String level = heading.substring(0, heading.indexOf(' ') + 1);
        Matcher next = Pattern.compile("\n#{1," + (level.length() - 1) + "} ").matcher(text);
        int end = next.find(at + heading.length() + 1) ? next.start() : text.length();
        return text.substring(at, end);
    }

    /**
     * Every {@code researchzosho settings set} line the service's part of BEDROCK.md and ACCOUNTS.md's Bedrock section print is taken as
     * printed: the setting is one `settings set` knows, and its value one it takes (the same two checks the command makes).
     */
    @Test
    void everySettingsSetLineOfTheServicesSectionsIsTakenAsPrinted() throws Exception {
        List<String> lines = new ArrayList<>();
        for (String part : List.of(section(guide(), "## For a service with accounts"), section(accounts(), "### Amazon Bedrock"))) {
            Matcher m = Pattern.compile("researchzosho settings set (\\S+) ([^\\s`]+)").matcher(part);
            while (m.find()) lines.add(m.group(1) + " " + m.group(2));
        }
        assertTrue(lines.size() >= 3, "the instrument: the pages' settings lines were found: " + lines);
        for (String line : lines) {
            String name = line.substring(0, line.indexOf(' ')), value = line.substring(line.indexOf(' ') + 1);
            Settings.Setting s = Settings.named(name);
            assertNotNull(s, "researchzosho settings set " + line + ": no setting is named " + name);
            assertEquals("", Settings.refuse(s, value), "researchzosho settings set " + line);
        }
        for (String v : List.of("bedrock", "bedrock:us-east-1", "bedrock:us-gov-west-1", "bedrock:cn-north-1")) {
            assertEquals("", Settings.refuse(Settings.named("drive"), v), v);
            assertEquals("", Settings.refuse(Settings.named("embed"), v), v);
        }
        assertEquals("", Settings.refuse(Settings.named("job_drives"), "bedrock:us-east-1,http://127.0.0.1:8080"));
        assertFalse(Settings.refuse(Settings.named("drive"), "bedrock:nowhere").isEmpty(), "a region that is no region");
        assertFalse(Settings.refuse(Settings.named("judge_drive"), "bedrock:us-east-1").isEmpty(), "only the settings the pages give take Bedrock");
        assertFalse(Settings.refuse(Settings.named("bedrock.endpoint"), "vpce.example").isEmpty(), "the endpoint is an address");
    }

    @Test
    void everyCommandTheGuideGivesExists() throws Exception {
        assertTrue(verbs().containsAll(List.of("rebuild", "service", "bedrock")), verbs().toString());
        assertEquals(List.of(), missing(guide()), "commands in docs/public/BEDROCK.md that the program does not have");
    }
}
