package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.files.Layer;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The fence that keeps this process's writes out of a library another process holds now ({@link NotHolder}) decides by the place, whichever
 * world each path is of. It compared paths with {@code startsWith}, which a plain path answers {@code false} to for a path of the file
 * layer without a word: a library worked through the layer and given up let a write by a plain path in (found by the layer's first run).
 */
class NotHolderLayerTest {

    @Test
    void aLibraryWorkedThroughTheLayerAndGivenUpRefusesAWriteByAPlainPathAndByItsOwn(@TempDir Path tmp) throws IOException {
        LibraryStore store = new LibraryStore(Layer.wrap(tmp.resolve("lib")));
        store.init();
        NotHolder.giveUp(store.root(), "another process holds this library now");
        Path plain = tmp.resolve("lib").resolve("catalog").resolve("frontier.md");
        assertEquals("another process holds this library now", NotHolder.why(plain), "a plain path into it");
        assertEquals("another process holds this library now", NotHolder.why(store.root().resolve("catalog").resolve("frontier.md")), "a path of the layer into it");
        assertThrows(NotHolder.Refused.class, () -> NotHolder.check(plain));
        assertThrows(NotHolder.Refused.class, () -> AtomicWrite.text(store.frontierFile(), "- a question\n"), "and the writers are refused");
        assertNull(NotHolder.why(tmp.resolve("elsewhere.md")), "a place outside it is not");
    }

    @Test
    void aPlainLibraryGivenUpRefusesAWriteByAPathOfTheLayer(@TempDir Path tmp) {
        Path root = tmp.resolve("lib");
        NotHolder.giveUp(root, "another process holds this library now");
        assertEquals("another process holds this library now", NotHolder.why(Layer.wrap(root).resolve("catalog").resolve("frontier.md")));
    }

    @Test
    void aFenceOnALibraryOfTheLayerIsAskedForAWriteByAPlainPath(@TempDir Path tmp) {
        Path root = Layer.wrap(tmp.resolve("lib"));
        NotHolder.fence(root, () -> "its lease was lost while this process was frozen");
        assertEquals("its lease was lost while this process was frozen", NotHolder.why(tmp.resolve("lib").resolve("raw").resolve("a.md")), "the fence is asked, and gives the library up");
        assertEquals("its lease was lost while this process was frozen", NotHolder.why(root.resolve("raw").resolve("b.md")));
        NotHolder.unfence(root);
    }
}
