package org.researchzosho.files;

import com.sun.nio.file.ExtendedOpenOption;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A program a conversion's test on Windows starts ({@link ConversionTest}): another program holding a file open as most Windows programs
 * hold the file they show, so that it cannot be removed or moved meanwhile; for the milliseconds it is given, or until it is killed (0).
 */
public final class ConversionHolder {
    private ConversionHolder() { }

    public static void main(String[] args) throws Exception {
        long ms = Long.parseLong(args[1]);
        try (FileChannel ch = FileChannel.open(Path.of(args[0]), StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE)) {
            System.out.println("holding");
            System.out.flush();
            Thread.sleep(ms > 0 ? ms : 600_000);
        }
    }
}
