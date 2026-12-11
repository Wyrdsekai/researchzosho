package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The notice of the install count (0.8.8) says what the check sends and why, and it is said in several places a person reads: the two
 * one-line installers, the npm launcher, the privacy page in the documents and on the site. Each says the program's own words, so no copy
 * says less than the program does, or something else.
 */
class InstallNoticeWordsTest {

    static Path root() {
        for (String c : new String[]{"..", "."}) if (Files.isDirectory(Path.of(c, "scripts")) && Files.isDirectory(Path.of(c, "npm"))) return Path.of(c);
        throw new IllegalStateException("the repository's root not found from " + Path.of("").toAbsolutePath());
    }

    static String words(String s) { return s.replaceAll("\\s+", " ").strip(); }

    static String read(Path p) throws IOException { return Files.readString(p, StandardCharsets.UTF_8); }

    static String between(String text, String from, String to) {
        int a = text.indexOf(from);
        assertTrue(a >= 0, "not found: " + from);
        int b = text.indexOf(to, a + from.length());
        assertTrue(b >= 0, "not found after it: " + to);
        return text.substring(a + from.length(), b);
    }

    @Test
    void everyCopyOfTheNoticeSaysTheProgramsWords() throws IOException {
        String notice = InstallCount.notice(), privacy = "What is kept, and for how long: " + InstallCount.PRIVACY;
        assertTrue(notice.contains("to know which versions and systems to keep supporting, how fast a fix reaches people"), "the reason");
        assertTrue(notice.endsWith("To turn the count off: researchzosho settings set install_count off (or set DO_NOT_TRACK=1)."), notice);
        Path root = root();
        List<String> places = new ArrayList<>();

        String sh = between(read(root.resolve("scripts/install-remote.sh")), "cat <<'NOTICE'\n", "\nNOTICE\n");
        assertEquals(words(notice + " " + privacy), words(sh), "the shell installer");
        places.add("install-remote.sh");

        StringBuilder ps = new StringBuilder();
        String ps1 = read(root.resolve("scripts/install.ps1"));
        Matcher m = Pattern.compile("(?m)^\\s*Write-Host '((?:[^']|'')*)'\\s*$").matcher(ps1.substring(ps1.indexOf("# what the program's check for a newer version sends")));
        while (m.find()) ps.append(m.group(1).replace("''", "'")).append('\n');
        assertEquals(words(notice + " " + privacy), words(ps.toString()), "the PowerShell installer");
        places.add("install.ps1");

        for (String copy : new String[]{"site/install", "site/install.ps1"}) {
            Path p = root.resolve(copy);
            if (Files.exists(p)) { assertEquals(read(root.resolve(copy.equals("site/install") ? "scripts/install-remote.sh" : "scripts/install.ps1")), read(p), copy + " is a copy"); places.add(copy); }
        }

        String npm = between(read(root.resolve("npm/bin/index.js")), "const NOTICE = '", "';\n").replace("\\'", "'");
        assertEquals(notice, npm, "the npm launcher");
        places.add("npm launcher");

        Path doc = Files.exists(root.resolve("docs/public/PRIVACY.md")) ? root.resolve("docs/public/PRIVACY.md") : root.resolve("docs/PRIVACY.md");
        StringBuilder quote = new StringBuilder();
        for (String line : read(doc).split("\n")) if (line.startsWith("> ")) quote.append(line.substring(2)).append(' ');
        assertEquals(notice, words(quote.toString()), "PRIVACY.md quotes it word for word");
        places.add("PRIVACY.md");

        Path page = root.resolve("site/privacy.html");
        if (Files.exists(page)) {   // the site is not in the public tree
            String p = between(read(page), "<blockquote><p>", "</p></blockquote>").replace("&#x27;", "'").replace("&amp;", "&");
            assertEquals(notice, words(p), "the site's privacy page");
            String html = read(page);
            for (String from : new String[]{"<link rel=\"stylesheet\" href=\"http", "src=\"http", "src=\"//", "@import", "url(http"})
                assertFalse(html.contains(from), "the privacy page loads nothing from another site: " + from);
            places.add("privacy.html");
        }
        // the two installers, the npm launcher and PRIVACY.md are in every tree; the site's two copies and its privacy page only where the site is
        assertTrue(places.size() >= (Files.isDirectory(root.resolve("site")) ? 7 : 4), "the instrument: the copies were found: " + places);
    }
}
