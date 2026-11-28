package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The relations a graph build makes from predicates.md and the enabled fields are kept between builds. A build after the file changed, or
 * after a field was switched off or on, reads the relations as they now are; and what one build's graph does to its relations reaches no
 * other build.
 */
class GraphKeptRelationsTest {

    static LibraryStore store(Path tmp) throws Exception {
        LibraryStore s = new LibraryStore(tmp.resolve("lib"));
        s.init();
        return s;
    }

    @Test
    void aChangedFileIsReadAtTheNextBuild(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        assertNull(Graph.build(store).predicates().resolve("keeper of"));
        Graph.predicate(store, "custodian-of", "is the custodian of", List.of("keeper of"));
        assertEquals("custodian-of", Graph.build(store).predicates().resolve("keeper of"), "a relation written to the file after a build");

        // other words of the same length, and the file's time put back: the words decide, not the file's size or time
        Path file = Graph.predicatesFile(store);
        FileTime when = Files.getLastModifiedTime(file);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, text.replace("keeper of", "warden of"), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, when);
        Graph g = Graph.build(store);
        assertNull(g.predicates().resolve("keeper of"), "a name taken out of the file");
        assertEquals("custodian-of", g.predicates().resolve("warden of"), "a name put into the file");

        Files.delete(file);
        assertNull(Graph.build(store).predicates().resolve("warden of"), "the file gone");
    }

    @Test
    void aFieldSwitchedOffAndOnIsReadAtTheNextBuild(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        assertEquals("fork-of", Graph.build(store).predicates().resolve("forked from"), "the software field is on by default");
        Profiles.disable(store, "software");
        assertNull(Graph.build(store).predicates().resolve("forked from"), "switched off");

        // switched on again by the library's own line, predicates.md untouched: only the fields have changed
        Path library = store.root().resolve("catalog").resolve("library.md");
        List<String> lines = new ArrayList<>();
        for (String line : Files.readAllLines(library, StandardCharsets.UTF_8)) lines.add(line.startsWith("profiles:") ? line + ", software" : line);
        Files.write(library, lines, StandardCharsets.UTF_8);
        assertEquals("fork-of", Graph.build(store).predicates().resolve("forked from"), "switched on again");
    }

    @Test
    void oneBuildsRelationsAreItsOwn(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        Graph first = Graph.build(store);
        first.predicates().alias("custodian-of", "is the custodian of", List.of("keeper of"));
        assertEquals("custodian-of", first.predicates().resolve("keeper of"));
        assertNull(Graph.build(store).predicates().resolve("keeper of"), "a name added to one graph's relations is in no other graph's");
    }
}
