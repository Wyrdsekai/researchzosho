package org.researchzosho.files;

import java.nio.file.FileSystems;
import java.nio.file.Path;

/** A program a test starts ({@link StrictChildProcessTest}): says what file system it runs on, whether strict mode is on, and whether a step out is refused in it. */
public final class StrictChild {
    private StrictChild() { }

    public static void main(String[] args) {
        System.out.println("provider=" + FileSystems.getDefault().provider().getClass().getName());
        System.out.println("strict=" + Strict.on());
        Path root = Layer.root(Path.of(args[0]).resolve("lib"));
        LayerEscape e = Strict.provoked(() -> root.resolve("x").toFile());
        System.out.println("escape=" + (e != null ? "refused" : "none"));
    }
}
