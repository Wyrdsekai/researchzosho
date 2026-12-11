package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The use lock's file is opened only by {@link UseLock}, once per process (A-L7): on Linux and macOS a lock taken through one descriptor of
 * a file is let go when the process closes ANY descriptor of that file, so a second road that opened and closed it would silently let the
 * library go. Every name of the file in the program's sources is read here: UseLock's own, and HomeMove's list of what stays behind in a
 * settings folder that moves (a name it compares, never a file it opens).
 */
class UseLockSourceTest {
    static Path main() { return Files.exists(Path.of("src")) ? Path.of("src", "main", "java") : Path.of("librarian", "src", "main", "java"); }

    @Test
    void onlyUseLockOpensTheLockFileAndHomeMoveOnlyNamesIt() throws Exception {
        List<String> naming = new ArrayList<>();
        try (Stream<Path> s = Files.walk(main())) {
            for (Path p : s.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    if (!l.contains("UseLock.FILE") && !l.contains("library-in-use") && !l.contains("UseLock.HOLDERS")) continue;
                    String name = p.getFileName().toString();
                    if (name.equals("UseLock.java")) continue;   // its own: the one channel, opened once and kept open
                    naming.add(name + ": " + l.strip());
                }
            }
        }
        assertEquals(1, naming.size(), "the lock's file named outside UseLock: " + naming);
        assertEquals(true, naming.get(0).startsWith("HomeMove.java:") && naming.get(0).contains("List.of(\"update.lock\", UseLock.FILE, UseLock.HOLDERS)"), naming.toString());
    }
}
