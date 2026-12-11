package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.AtomicWrite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the test switch takes into a new root's layer, and what it says of it: a test's own fixtures, written in the clear before the
 * library is opened, are taken in without a word (the device's case); a file the PROGRAM wrote there round the layer before it opened
 * the library through it is reported by the guard, and fails the test it happened in, unless the writer is an exit named in
 * layer-outside.txt.
 */
class SwitchTakeInTest {
    @Test
    void aFileTheProgramWroteRoundTheLayerBeforeTheLibraryOpenedIsReportedAndATestsIsNot(@TempDir Path tmp) throws Exception {
        assumeTrue(SealSwitch.on(), "the test switch's taking-in (-Player=encrypted)");
        SealGuard.problems();   // what earlier tests of this process left is theirs
        Path folder = Files.createDirectories(tmp.resolve("new-library"));
        Files.writeString(folder.resolve("fixture.md"), "a test's own fixture", StandardCharsets.UTF_8);   // the test's
        AtomicWrite.text(folder.resolve("made-by-the-program.md"), "the program's, round the layer");   // the program's (main code), by a plain path
        Path root = Layer.wrap(folder);
        assertEquals("a test's own fixture", Files.readString(root.resolve("fixture.md"), StandardCharsets.UTF_8), "taken in");
        assertEquals("the program's, round the layer", Files.readString(root.resolve("made-by-the-program.md"), StandardCharsets.UTF_8), "taken in too");
        List<String> said = SealGuard.problems();
        assertEquals(1, said.size(), said.toString());
        assertTrue(said.get(0).contains("made-by-the-program.md") && said.get(0).contains("made by the program round the layer at org.researchzosho.librarian.AtomicWrite"), said.get(0));
        assertFalse(said.get(0).contains("fixture.md"));
    }

    @Test
    void anExitNamedInLayerOutsideIsNotReported() {
        assertTrue(SealSwitch.namedExit("org.researchzosho.librarian.Holds.fileOf:40"), "named: exit librarian/Holds.java");
        assertTrue(SealSwitch.namedExit("org.researchzosho.librarian.LibraryArchive$Unpack.put:12"), "an inner class of a named file");
        assertFalse(SealSwitch.namedExit("org.researchzosho.librarian.AtomicWrite.text:25"), "not named as an exit");
        assertFalse(SealSwitch.namedExit("org.researchzosho.librarian.ChildLibraries.start:3"), "named, but as toFile, not as an exit");
    }
}
