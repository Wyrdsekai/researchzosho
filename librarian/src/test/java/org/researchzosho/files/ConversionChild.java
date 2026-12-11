package org.researchzosho.files;

import java.nio.file.Path;
import java.util.List;

/**
 * A program the conversion's kill test starts ({@link ConversionKillTest}): converts one folder the way it is told, with the person's key in
 * the key folder it is given, saying each file done on its output, until it ends or is killed.
 */
public final class ConversionChild {
    private ConversionChild() { }

    public static void main(String[] args) throws Exception {
        Conversion.Way way = Conversion.Way.valueOf(args[0]);
        Path folder = Path.of(args[1]), keys = Path.of(args[2]);
        String id = args[3];
        Keys.personFolder(() -> keys);
        Conversion.Root root = way == Conversion.Way.ENCRYPT
                ? new Conversion.Root(folder, Layer.LIBRARY, new LibraryKey(KeyFile.readIn(keys, id)), RootRecord.PERSON, id)
                : Conversion.Root.toOpen(folder, Layer.LIBRARY);
        Conversion.run(List.of(root), way, (fd, f, bd, b) -> { System.out.println("done " + fd + " of " + f); System.out.flush(); });
        System.out.println("finished");
    }
}
