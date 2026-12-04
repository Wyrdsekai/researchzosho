package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tests run in two tiers (0.8.5). The public CI runs the first ({@code -Ptier=one}): every test class but those of
 * {@code librarian/gates-only-tests.txt}, which start a real program, open a raw socket, sleep or measure real time, and run with all the
 * rest on the maintainers' machines before each release. This test keeps the list honest: a test class that does one of the three
 * things a look at its source can tell (starts a program, opens a raw socket, sleeps) and is not on the list fails here, with the line
 * to add; and every class on the list exists.
 */
class TiersTest {

    /** What a look at a test's source can tell: it starts a program, opens a raw socket, or sleeps. */
    static final Pattern SECOND_TIER = Pattern.compile("ProcessBuilder|ProcessHandle|Runtime\\.getRuntime\\(\\)\\.exec|\\.destroyForcibly\\(|new ServerSocket|ServerSocketChannel|new Socket\\(|Thread\\.sleep\\(");

    static Path module() {
        for (String c : new String[]{".", "librarian"}) if (Files.isRegularFile(Path.of(c, "gates-only-tests.txt"))) return Path.of(c);
        throw new IllegalStateException("gates-only-tests.txt not found from " + Path.of("").toAbsolutePath());
    }

    static Set<String> listed() throws IOException {
        Set<String> out = new TreeSet<>();
        for (String line : Files.readAllLines(module().resolve("gates-only-tests.txt"), StandardCharsets.UTF_8)) if (!line.isBlank() && !line.startsWith("#")) out.add(line.strip());
        return out;
    }

    @Test
    void everyTestClassThatStartsAProgramOpensARawSocketOrSleepsIsOnTheGatesList() throws IOException {
        Path sources = module().resolve("src/test/java");
        Set<String> listed = listed();
        List<String> missing = new ArrayList<>(), all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.getFileName().toString().endsWith("Test.java"))::iterator) {
                String name = sources.relativize(f).toString().replace('\\', '/').replaceAll("\\.java$", "").replace('/', '.');
                all.add(name);
                if (name.equals(TiersTest.class.getName())) continue;   // its own pattern names them
                if (SECOND_TIER.matcher(Files.readString(f, StandardCharsets.UTF_8)).find() && !listed.contains(name)) missing.add(name);
            }
        }
        assertTrue(all.size() > 500, "the instrument: the test sources were found (" + all.size() + " classes)");
        assertEquals(List.of(), missing, "these test classes start a program, open a raw socket or sleep: add each to librarian/gates-only-tests.txt, "
                + "so that the public CI (the first tier) does not run them and the release gates do");
        List<String> gone = new ArrayList<>();
        for (String name : listed) if (!all.contains(name)) gone.add(name);
        assertEquals(List.of(), gone, "listed in librarian/gates-only-tests.txt, and no such test class is there any more");
    }
}
