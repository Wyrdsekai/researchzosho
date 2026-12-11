package org.researchzosho.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.librarian.AtomicWrite;
import org.researchzosho.librarian.QuietHome;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The file layer of stage 1: a pass-through that changes nothing a file holds, and, in strict mode (the suite's), makes every step out of
 * it loud. What works through it works on a plain folder; the reverse is what the strict mode is for.
 */
class LayerTest {
    private static final ObjectMapper M = new ObjectMapper();

    /** The same steps on a folder, through whatever path it is given: written, appended, moved, copied, listed, read back. */
    private static TreeMap<String, String> steps(Path root) throws IOException {
        Files.createDirectories(root.resolve("catalog").resolve("jobs"));
        Files.writeString(root.resolve("catalog").resolve("library.md"), "name: a library\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("catalog").resolve("changes.log"), "1\tone\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("catalog").resolve("changes.log"), "2\ttwo\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        AtomicWrite.text(root.resolve("catalog").resolve("frontier.md"), "- a question\n");
        ObjectNode o = M.createObjectNode().put("a", 1);
        JsonFiles.write(M.writerWithDefaultPrettyPrinter(), root.resolve("catalog").resolve("jobs").resolve("J-1.json"), o);
        assertEquals(1, JsonFiles.read(M, root.resolve("catalog").resolve("jobs").resolve("J-1.json")).path("a").asInt());
        Files.move(root.resolve("catalog").resolve("jobs").resolve("J-1.json"), root.resolve("catalog").resolve("jobs").resolve("J-2.json"), StandardCopyOption.ATOMIC_MOVE);
        Files.copy(root.resolve("catalog").resolve("library.md"), root.resolve("catalog").resolve("library.bak"));
        try (FileChannel ch = FileChannel.open(root.resolve("catalog").resolve("changes.log"), StandardOpenOption.READ)) {
            ByteBuffer b = ByteBuffer.allocate(3);
            ch.read(b, 6);
            assertEquals("2\tt", new String(b.array(), StandardCharsets.UTF_8), "a read by position");
        }
        TreeMap<String, String> seen = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) seen.put(root.relativize(p).toString(), Files.isDirectory(p) ? "/" : Files.readString(p, StandardCharsets.UTF_8));
        }
        return seen;
    }

    @Test
    void whatIsDoneThroughTheLayerIsWhatIsDoneOnThePlainFolder(@TempDir Path tmp) throws IOException {
        Path wrapped = Layer.wrap(tmp.resolve("through"));
        assertTrue(Layer.wrapped(wrapped));
        TreeMap<String, String> through = steps(wrapped), plain = steps(tmp.resolve("plain"));
        assertEquals(plain, through, "the same files, the same contents");
        if (!SealSwitch.on()) assertTrue(Files.isRegularFile(tmp.resolve("through").resolve("catalog").resolve("library.md")), "and on the disk where the layer's path says");   // encrypted, it lies under its encrypted names (SealedLayerTest)
    }

    @Test
    void theLayerKeepsAListingThatOpensRelativeToItself(@TempDir Path tmp) throws IOException {
        Path wrapped = Layer.wrap(tmp);
        Files.writeString(wrapped.resolve("a.txt"), "a");
        boolean secure;
        try (DirectoryStream<Path> p = Files.newDirectoryStream(tmp)) { secure = p instanceof SecureDirectoryStream<Path>; }
        try (DirectoryStream<Path> d = Files.newDirectoryStream(wrapped)) {
            if (secure) assertInstanceOf(SecureDirectoryStream.class, d, "where the platform's listing is a secure one, so is the layer's");
            List<Path> names = new ArrayList<>(); for (Path p : d) names.add(p);
            assertEquals(1, names.size());
            assertTrue(Layer.wrapped(names.get(0)), "what a listing of the layer gives is the layer's");
        }
    }

    @Test
    void aRecordKeepsTheAbsolutePlaceAsTheReleasedVersionsWriteItAndReadsBothForms(@TempDir Path tmp) {
        Path root = Layer.wrap(tmp.resolve("lib"));
        String released = tmp.resolve("lib").resolve("catalog").resolve("jobs").resolve("J-1.json").toAbsolutePath().normalize().toString();
        assertEquals(released, Layer.keep(root, root.resolve("catalog").resolve("jobs").resolve("J-1.json")), "what a released version writes, byte for byte");
        assertEquals(tmp.resolve("elsewhere.pdf").toAbsolutePath().toString(), Layer.keep(root, tmp.resolve("elsewhere.pdf")), "a file outside the library keeps its place");
        for (String form : new String[]{released, "catalog/jobs/J-1.json"}) {
            Path back = Layer.kept(root, form);
            assertTrue(Layer.wrapped(back), "read through the layer: " + form);
            assertTrue(Layer.same(back, tmp.resolve("lib").resolve("catalog").resolve("jobs").resolve("J-1.json")), form);
        }
        assertFalse(Layer.wrapped(Layer.kept(root, tmp.resolve("elsewhere.pdf").toAbsolutePath().toString())), "and a place outside the library stays plain");
    }

    @Test
    void theLayerEndsAtItsRoot(@TempDir Path tmp) throws IOException {
        Path root = Layer.wrap(tmp.resolve("lib"));
        assertTrue(Layer.wrapped(root.resolve("catalog")), "inside the root: the layer's");
        assertFalse(Layer.wrapped(root.getParent()), "the folder the root is in: plain");
        assertFalse(Layer.wrapped(root.resolveSibling("lib-backups")), "a folder beside it: plain");
        assertFalse(Layer.wrapped(root.resolve("..").resolve("b").normalize()), "past it by ..: plain");
        assertFalse(Layer.wrapped(root.resolve("catalog").resolve("..").resolve("..").resolve("b").toAbsolutePath().normalize()));
        assertFalse(Layer.wrapped(Layer.besideRoot(root)), "and the root named for work beside it: plain");
        Files.createDirectories(root.resolve("catalog").resolve("jobs"));   // the folders above made through the layer, the root among them
        assertTrue(SealSwitch.on() ? Files.isDirectory(root.resolve("catalog").resolve("jobs")) : Files.isDirectory(tmp.resolve("lib").resolve("catalog").resolve("jobs")), "on the disk (under the encryption switch, by their encrypted names)");
        assertTrue(Layer.wrapped(root.toRealPath()), "the root's real place, links followed, is the layer's too (on macOS /var is /private/var)");
        assertTrue(Layer.wrapped(root.resolve("catalog").toRealPath().resolve("jobs")));
        if (Strict.on()) {
            Path outside = root.getParent().resolve("lib");   // the root's place, reached from outside: a plain path
            assertNotNull(Strict.provoked(() -> outside.equals(root)), "inside against outside is a plain path against one of the layer");
            assertNull(Strict.provoked(() -> { try { Files.writeString(root.getParent().resolve("beside.txt"), "x"); } catch (IOException x) { throw new RuntimeException(x); } }), "a write beside the library is a plain write, outside every root");
        }
    }

    @Test
    void aRootReachedThroughALinkIsKnownByItsRealPlaceToo(@TempDir Path tmp) throws IOException {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", QuietHome.quiet(tmp.resolve("home")).toRealPath().toString()); Config.invalidate();
        try {
            Path real = Files.createDirectories(Config.home().resolve("lib"));   // the library's folder, named by the program by its real place
            Path link = tmp.resolve("lib-link");
            try { Files.createSymbolicLink(link, real); }
            catch (UnsupportedOperationException | IOException noLinks) { assumeTrue(false, "a symbolic link can be made here"); }
            Path root = Layer.wrap(link);   // the library opened through the link
            Files.createDirectories(root.resolve("catalog"));
            Path byReal = Path.of(real.toString()).resolve("catalog").resolve("x.md");
            assertTrue(Layer.wrapped(Layer.within(byReal)), "a record that holds the real place is read through the layer");
            assertTrue(Layer.wrapped(Layer.kept(root, byReal.toString())));
            assertTrue(Layer.wrapped(Layer.through(root, byReal)));
            assertTrue(Layer.same(Layer.kept(root, byReal.toString()), root.resolve("catalog").resolve("x.md")), "under the root, as the link names it");
            if (Strict.on()) {
                LayerEscape e = Strict.provoked(() -> { try { AtomicWrite.text(real.resolve("catalog").resolve("by-real-name.md"), "clear\n"); } catch (IOException x) { throw new RuntimeException(x); } });
                assertNotNull(e, "the program's own plain path into the library by its real place is a step out, as by the link's name");
            }
        } finally { System.setProperty("user.home", home); Config.invalidate(); }
    }

    @Test
    void anActsMarkCoversTheActAndNotANameLookedUpInsideTheLibrary(@TempDir Path tmp) throws IOException {
        assumeTrue(Strict.on(), "strict mode (the suite's)");
        String home = System.getProperty("user.home");
        System.setProperty("user.home", QuietHome.quiet(tmp.resolve("home")).toString()); Config.invalidate();
        try {
            Path folder = Config.home().resolve("libraries").resolve("ann");   // a library's folder, as the service names it
            Path root = Layer.wrap(folder.resolve("library"));
            Files.createDirectories(root.resolve("catalog"));
            Files.writeString(root.resolve("catalog").resolve("library.md"), "name: a library\n");
            Path marked = Layer.asItLies(folder);   // given to an act: a copy, a move, a measure, a removal, a listing
            assertTrue(actOf(marked.resolve("library")), "the library's root, in the folder the act was given, is the act's");
            assertTrue(actOf(marked.resolve("library-home").resolve("config")), "and what lies beside it");
            assertTrue(actOf(marked.resolve("library").getParent()), "and a folder up");
            assertFalse(actOf(marked.resolve("library").resolve("catalog").resolve("library.md")), "a name looked up inside the library is not");
            try (Stream<Path> s = Files.walk(marked)) { assertTrue(s.allMatch(LayerTest::actOf), "what the act's own listing gives is the act's, inside the library too"); }
            LayerEscape e = Strict.provoked(() -> { try { AtomicWrite.text(marked.resolve("library").resolve("catalog").resolve("moved-from.txt"), "was\n"); } catch (IOException x) { throw new RuntimeException(x); } });
            assertNotNull(e, "the program writing a file of the library by its clear name from an act's folder is a step out");
            assertNull(Strict.provoked(() -> { try { AtomicWrite.text(Layer.exit(marked.resolve("library").resolve("catalog").resolve("moved-from.txt")), "was\n"); } catch (IOException x) { throw new RuntimeException(x); } }), "unless it is named as an exit");
        } finally { System.setProperty("user.home", home); Config.invalidate(); }
    }

    /** Whether a path carries an act's mark. */
    static boolean actOf(Path p) { return p instanceof LayerPath l && l.asItLies; }

    @Test
    void aProgramIsGivenPlainCopiesAndWhatItWritesComesBack(@TempDir Path tmp) throws IOException {
        Path root = Layer.wrap(tmp.resolve("lib"));
        Path in = root.resolve("page.png"), out = root.resolve("pieces");
        Files.createDirectories(root);
        Files.writeString(in, "picture");
        Path scratch;
        try (PlainCopies plain = PlainCopies.open()) {
            Path given = plain.in(in), place = plain.out(out);
            assertFalse(Layer.wrapped(given)); assertFalse(Layer.wrapped(place));
            assertEquals("picture", Files.readString(given), "the program reads a plain copy");
            Files.createDirectories(place);
            Files.writeString(place.resolve("01.png"), "piece");   // what the program writes, by its text
            assertTrue(Layer.same(plain.back(place.resolve("01.png")), out.resolve("01.png")), "a path the program names is named where it lies after");
            Path up = given; while (up != null && !up.getFileName().toString().startsWith("rz-plain-")) up = up.getParent();
            scratch = up;
            assertTrue(given.endsWith(tmp.getFileName().resolve("lib").resolve("page.png")), "the copy has the same names above it as the file: " + given);
        }
        assertEquals("piece", Files.readString(out.resolve("01.png")), "written back into the layer");
        assertFalse(Files.exists(scratch), "and the scratch folder is gone");
        Path plainFile = tmp.resolve("plain.txt");
        try (PlainCopies plain = PlainCopies.open()) { assertSame(plainFile, plain.in(plainFile), "a plain path is given as it is: nothing is copied"); }
    }

    // ---- strict mode ----

    @Test
    void theSuitesProcessRunsOnTheStrictPlainWorld(@TempDir Path tmp) {
        assumeTrue(Strict.on(), "strict mode (the suite's)");
        assertInstanceOf(StrictDefaultProvider.class, FileSystems.getDefault().provider(), "Java's own file system is the layer's plain world");
        assertTrue(Layer.wrapped(Layer.root(tmp)), "and every library's root goes through the layer");
    }

    @Test
    void theOldFileApiOfAPathOfTheLayerIsRefused(@TempDir Path tmp) {
        assumeTrue(Strict.on(), "strict mode (the suite's)");
        Path root = Layer.wrap(tmp);
        LayerEscape e = Strict.provoked(() -> root.resolve("x").toFile());
        assertNotNull(e, "toFile() of a path of the layer is a step out");
        assertTrue(e.getMessage().contains("toFile()"), e.getMessage());
        assertNotNull(Strict.provoked(() -> { try (FileChannel ch = FileChannel.open(Files.writeString(root.resolve("m"), "m"), StandardOpenOption.READ)) { ch.map(FileChannel.MapMode.READ_ONLY, 0, 1); } catch (IOException x) { throw new RuntimeException(x); } }), "and so is a memory-mapping");
    }

    @Test
    void aComparisonAPlainPathWouldAnswerFalseToWithoutAWordIsRefused(@TempDir Path tmp) {
        assumeTrue(Strict.on(), "strict mode (the suite's)");
        Path root = Layer.wrap(tmp.resolve("lib")), plain = tmp.resolve("lib");
        assertNotNull(Strict.provoked(() -> plain.equals(root)), "a plain path's equals of a path of the layer");
        assertNotNull(Strict.provoked(() -> plain.resolve("a").startsWith(root)), "a plain path's startsWith");
        assertNotNull(Strict.provoked(() -> root.equals(plain)), "and the other way round");
        assertNotNull(Strict.provoked(() -> root.startsWith(plain)));
        assertNotNull(Strict.provoked(() -> plain.relativize(root.resolve("a"))));
        assertNotNull(Strict.provoked(() -> root.compareTo(plain)));
        assertNotNull(Strict.provoked(() -> { try { Files.isSameFile(plain, root); } catch (IOException x) { throw new RuntimeException(x); } }));
        assertTrue(Layer.same(plain, root), "the helper compares the places");
        assertTrue(Layer.under(plain.resolve("a"), root));
    }

    @Test
    void aPlainPathTheProgramMadeAndUsesInsideALibrarysRootIsRefusedAndATestsIsNot(@TempDir Path tmp) throws IOException {
        assumeTrue(Strict.on(), "strict mode (the suite's)");
        String home = System.getProperty("user.home");
        System.setProperty("user.home", QuietHome.quiet(tmp.resolve("home")).toString()); Config.invalidate();
        try {
            Path own = Config.home().resolve("lib");   // a plain path the program made itself, from a setting
            Layer.wrap(own);                            // and a library's root, worked through the layer
            Path fixture = Path.of(own.toString()).resolve("catalog").resolve("frontier.md");   // the same place, as the test names it
            Files.createDirectories(fixture.getParent());
            Files.writeString(fixture, "a test's own fixture, written plainly\n");
            assertNull(Strict.provoked(() -> { try { AtomicWrite.text(fixture, "the program's, by the test's path\n"); } catch (IOException x) { throw new RuntimeException(x); } }), "a path the test made may be handed to the program");
            LayerEscape e = Strict.provoked(() -> { try { AtomicWrite.text(own.resolve("catalog").resolve("frontier.md"), "the program's\n"); } catch (IOException x) { throw new RuntimeException(x); } });
            assertNotNull(e, "the program's own plain path into the library (from a setting, a text, a record) is a step out");
            assertTrue(e.getMessage().contains("inside the library"), e.getMessage());
            assertNotNull(Strict.provoked(() -> { try { AtomicWrite.text(Layer.asItLies(own).resolve("catalog").resolve("frontier.md"), "under an act's mark\n"); } catch (IOException x) { throw new RuntimeException(x); } }), "an act's mark on the library does not cover writing a file of it by name");
            assertNull(Strict.provoked(() -> { try { AtomicWrite.text(Layer.exit(own.resolve("catalog").resolve("frontier.md")), "named as an exit\n"); } catch (IOException x) { throw new RuntimeException(x); } }), "a named exit does");
            assertNull(Strict.provoked(() -> { try { AtomicWrite.text(Config.home().resolve("outside.md"), "elsewhere\n"); } catch (IOException x) { throw new RuntimeException(x); } }), "nor the program's own path outside every library");
        } finally {
            System.setProperty("user.home", home); Config.invalidate();
            if (SealSwitch.on()) {   // this test writes into the library round the layer on purpose (a test's own plain path); under the encryption switch those clear files are taken away again, or the guard would find them
                Path clear = tmp.resolve("home").resolve(".researchzosho").resolve("lib").resolve("catalog");
                try (Stream<Path> s = Files.walk(clear)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } catch (NoSuchFileException gone) { /* none */ }
            }
        }
    }
}
