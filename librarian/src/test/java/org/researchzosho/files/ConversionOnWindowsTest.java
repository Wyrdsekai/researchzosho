package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A file of the library that another program holds open while it is converted, on Windows itself: a program that holds a file as most
 * Windows programs hold the file they show ({@link ConversionHolder}), so that Windows refuses its removal and its move. A hold of a
 * moment (a scanner, an indexer, a sync tool) is looked at again and the run goes through; a hold that lasts stops it with IN_USE, nothing
 * lost, and the run goes on once the program has let go. Starts programs: gates-only.
 */
class ConversionOnWindowsTest {
    @TempDir Path tmp;

    static Process hold(Path file, long ms) throws Exception {
        Process p = ConversionKillTest.program(ConversionHolder.class, file.toString(), Long.toString(ms));
        assertEquals("holding", new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine());
        return p;
    }

    @Test
    void aHoldOfAMomentIsRiddenOutAndOneThatLastsStopsTheRunWithNothingLost() throws Exception {
        assumeTrue(Seal.WINDOWS, "Windows's own refusal of a file a program holds open");
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("a.md"), "harbour");
        Files.writeString(at.resolve("raw").resolve("b.md"), "lamp");
        Map<String, String> before = ConversionTest.snapshot(at, false);   // after a stop a folder's time may be the conversion's
        Conversion.Root r = new Conversion.Root(at, Layer.LIBRARY, new LibraryKey(Keys.newKeyBytes()), RootRecord.PERSON, "lib_held");
        Process p = hold(at.resolve("a.md"), 700);   // a moment, shorter than the looks again
        try { Conversion.run(List.of(r), Conversion.Way.ENCRYPT, null); }
        finally { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }
        assertNull(Conversion.marked(at), "ridden out: the run went through");
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        ConversionTest.sameTree(before, ConversionTest.snapshot(sealed, false), "encrypted whole");
        Path bDisk = Layer.platform(((SealedProvider) ((LayerPath) sealed).fs.provider).sealed.disk(Layer.platform(sealed.resolve("raw").resolve("b.md"))));
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        p = hold(bDisk, 0);   // until it is killed
        try {
            Conversion.Stopped st = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
            assertEquals(Conversion.What.IN_USE, st.finding().what());
            assertEquals("raw/b.md", st.finding().path());
            assertEquals(Conversion.Way.OPEN, Conversion.marked(at), "the mark kept");
            assertTrue(Files.isRegularFile(bDisk), "the sealed source stays");
        } finally { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        ConversionTest.sameTree(before, ConversionTest.snapshot(at, false), "opened whole once the program let go");
    }
}
