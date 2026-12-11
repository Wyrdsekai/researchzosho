package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An encrypted library treats names exactly, on every system: names that differ in upper and lower case, or in how an accented letter is
 * written (composed or decomposed), are different files, and a listing gives each name back byte for byte as it was written. A plain
 * folder on macOS or Windows treats them as one; this test says what the plain folder of the machine it runs on does beside it (for stage
 * 5's documents), and asserts only what the encrypted library does.
 */
class SealedNamesExactTest {
    static final String COMPOSED = Normalizer.normalize("café-notes.md", Normalizer.Form.NFC), DECOMPOSED = Normalizer.normalize("café-notes.md", Normalizer.Form.NFD);

    @Test
    void aNameThatIsNotWholeUnicodeTextIsRefusedAndNeverSharesADiskName() throws Exception {
        // a title cut inside an emoji pair: an unpaired surrogate, which UTF-8 cannot write (Linux and macOS refuse such a path outright;
        // Windows takes it). Encoded the ordinary way it becomes "?", and two such names would share one disk name
        Seal.Keys k = new Seal.Keys(SealedLayerTest.key(51), 1);
        for (String bad : List.of("title-\uD83D.md", "title-\uD83E.md", "\uDE00 alone.md")) {
            assertNull(Seal.nameBytes(bad), bad);
            FileSystemException e = assertThrows(FileSystemException.class, () -> k.diskName(bad));
            assertEquals(Seal.NOT_TEXT, e.getReason());
        }
        assertEquals("title-\uD83D\uDE00.md", new String(Seal.nameBytes("title-\uD83D\uDE00.md"), StandardCharsets.UTF_8), "a whole pair is a name like any other");
    }

    @Test
    void namesAreExactOnEverySystemAndAPlainFolderIsSaidBeside(@TempDir Path tmp) throws IOException {
        assertFalse(COMPOSED.equals(DECOMPOSED), "two ways of writing one name");
        Path plain = Files.createDirectories(tmp.resolve("plain")), root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(50));
        Files.createDirectories(root);
        List<String> said = new ArrayList<>();
        for (Path dir : List.of(plain, root)) {
            String where = dir == plain ? "plain folder" : "encrypted library";
            Files.writeString(dir.resolve("Notes.md"), "upper", StandardCharsets.UTF_8);
            said.add(where + ": 'notes.md' after 'Notes.md' was written: " + (Files.exists(dir.resolve("notes.md")) ? "found (the same file)" : "not there"));
            try { Files.writeString(dir.resolve("notes.md"), "lower", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); said.add(where + ": 'notes.md' made beside it"); }
            catch (FileAlreadyExistsException same) { said.add(where + ": 'notes.md' cannot be made beside it (the same file)"); }
            Files.writeString(dir.resolve(COMPOSED), "composed", StandardCharsets.UTF_8);
            said.add(where + ": the decomposed name after the composed one was written: " + (Files.exists(dir.resolve(DECOMPOSED)) ? "found (the same file)" : "not there"));
            TreeSet<String> names = new TreeSet<>();
            try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) { for (Path p : s) names.add(p.getFileName().toString()); }
            boolean asWritten = names.contains(COMPOSED);
            said.add(where + ": listed " + names.size() + " names; the accented one " + (asWritten ? "as it was written (composed)" : "in another form (decomposed by the disk)"));
        }
        System.out.println("On " + System.getProperty("os.name") + ":\n  " + String.join("\n  ", said));
        // what the encrypted library does, everywhere
        assertTrue(Files.exists(root.resolve("Notes.md")) && Files.exists(root.resolve("notes.md")), "two files");
        assertEquals("upper", Files.readString(root.resolve("Notes.md")));
        assertEquals("lower", Files.readString(root.resolve("notes.md")));
        assertFalse(Files.exists(root.resolve(DECOMPOSED)), "the decomposed name is another name");
        TreeSet<String> names = new TreeSet<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(root)) { for (Path p : s) names.add(p.getFileName().toString()); }
        assertEquals(new TreeSet<>(List.of("Notes.md", "notes.md", COMPOSED)), names, "each name back as it was written");
    }
}
