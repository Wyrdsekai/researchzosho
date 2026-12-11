package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Layer;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The guard on the programs' own folders ({@link OwnFolders}) decides by the place, whichever world each path is of. It compared paths with
 * {@code startsWith}, which a plain path answers {@code false} to for a path of the file layer without a word: a library kept under the
 * program's own folder (an account service's) and worked through the layer had its own file refused as the program's (found by the layer's
 * first run).
 */
class OwnFoldersLayerTest {
    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception {
        Path home = tmp.resolve("home");
        QuietHome.quiet(home);
        realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate();
    }

    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    @Test
    void aLibraryUnderTheProgramsFolderWorkedThroughTheLayerKeepsItsOwnFilesWhicheverPathNamesThem() throws Exception {
        LibraryStore inside = new LibraryStore(Layer.wrap(Config.home().resolve("accounts").resolve("lib-1")));
        inside.init();
        Path own = inside.root().resolve("catalog").resolve("translations").resolve("in").resolve("copy.md");
        Files.createDirectories(own.getParent());
        Files.writeString(own, "# A copy the library made\n");
        assertNull(OwnFolders.holding(own, inside), "by its path of the layer");
        assertNull(OwnFolders.holding(Path.of(own.toString()), inside), "and by a plain path to the same file: the library's own, not the program's");
        assertNotNull(OwnFolders.holding(Config.userConfigPath(), inside), "while the settings beside it are still the program's");
    }

    @Test
    void aPlainLibraryUnderTheProgramsFolderKeepsItsOwnFileNamedThroughTheLayer() throws Exception {
        Path root = Config.home().resolve("accounts").resolve("lib-2");
        LibraryStore plain = new LibraryStore(root);
        plain.init();
        assertNull(OwnFolders.holding(Layer.wrap(root).resolve("catalog").resolve("library.md"), plain));
    }
}
