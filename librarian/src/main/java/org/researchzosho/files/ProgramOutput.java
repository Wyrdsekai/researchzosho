package org.researchzosho.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A program's error output kept in a log file that may lie in the file layer ({@link Layer}): a plain log is appended to by the system,
 * as before; a log of the layer is written by a thread of this process, which reads what the program says and appends it through the
 * layer, since a program writes to a file only by its text.
 */
public final class ProgramOutput {
    private ProgramOutput() { }

    /** {@code pb} started with what it says on its error output appended to {@code log}. */
    public static Process startWithErrorsIn(ProcessBuilder pb, Path log) throws IOException {
        if (!Layer.wrapped(log)) {
            pb.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            return pb.start();
        }
        pb.redirectError(ProcessBuilder.Redirect.PIPE);
        Process p = pb.start();
        Thread t = new Thread(() -> {
            try (InputStream in = p.getErrorStream(); OutputStream out = Files.newOutputStream(log, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) { out.write(b, 0, n); out.flush(); }
            } catch (IOException e) { /* the program ended, or its log cannot be written: what it says is lost, as a redirect to a full disk loses it */ }
        }, "program-errors-" + p.pid());
        t.setDaemon(true);
        t.start();
        return p;
    }
}
