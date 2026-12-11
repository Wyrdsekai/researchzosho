package org.researchzosho.librarian;

import org.apache.lucene.store.Directory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.files.OnDisk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Lucene opens every file of an index by its folder's real path. An encrypted library's index folder that is a link to another disk would
 * then be written there in the clear: it is refused with a sentence a person can act on, and nothing is written beyond the link.
 */
class IndexFolderOutsideTest {
    @Test
    void anIndexFolderThatIsALinkOutOfAnEncryptedLibraryIsNotOpened(@TempDir Path tmp) throws Exception {
        assumeTrue(!System.getProperty("os.name").toLowerCase().contains("win"), "links need a privilege on Windows");
        Path root = OnDisk.sealed(tmp.resolve("lib"));
        Files.createDirectories(root);
        Path other = Files.createDirectories(tmp.resolve("other-disk"));
        Files.createSymbolicLink(root.resolve(".index"), other);
        IOException e = assertThrows(IOException.class, () -> LibrarianIndex.openDir(root.resolve(".index")));
        assertEquals("The search index's folder " + root.resolve(".index") + " is a link to " + other.toRealPath() + ", outside the encrypted library, which does not follow such a link, so the index is not opened there. Remove the link, then run researchzosho rebuild to build the index inside the library.", e.getMessage());
        try (Stream<Path> s = Files.list(other)) { assertEquals(0, s.count(), "nothing written beyond the link"); }
        Files.delete(root.resolve(".index"));
        try (Directory d = LibrarianIndex.openDir(root.resolve(".index"))) { assertTrue(d.listAll().length >= 0, "inside the library it opens"); }
    }
}
