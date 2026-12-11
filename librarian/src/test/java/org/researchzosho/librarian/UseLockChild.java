package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.files.Layer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A program the use lock's test starts ({@link PersonEncryptionProcessesTest}), as another command of the program would: "hold" opens a single
 * person's library, says so, and keeps it open until its input ends; "read" opens it and reads one page, saying what it read or the
 * sentence it was refused with.
 */
public final class UseLockChild {
    private UseLockChild() { }

    public static void main(String[] args) throws Exception {
        Config.invalidate();
        UseLock.who("search");   // as a command of the program says what it is
        Path lib = Path.of(args[1]);
        LibraryStore s = new LibraryStore(Layer.asItLies(lib));
        if (args[0].equals("hold")) {
            s.identity();
            System.out.println("holding");
            System.out.flush();
            while (System.in.read() >= 0) { /* until the test closes its input */ }
            return;
        }
        try { System.out.println("read: " + Files.readString(s.rawDir().resolve("lamp.md"))); }
        catch (IOException e) { System.out.println("refused: " + e.getMessage()); }
    }
}
