package org.researchzosho.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * JSON read from and written to a file through streams, so the file can be a path of the file layer ({@link Layer}): Jackson's own
 * {@code readTree(File)} and {@code writeValue(File, …)} go round the layer by the old file API. The same effects as those: a whole tree
 * read, a file made or replaced whole by what is written.
 */
public final class JsonFiles {
    private JsonFiles() { }

    /** The JSON tree in {@code f}. */
    public static JsonNode read(ObjectMapper m, Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) { return m.readTree(in); }
    }

    /** {@code f}'s JSON as a value of {@code type}. */
    public static <T> T read(ObjectMapper m, Path f, Class<T> type) throws IOException {
        try (InputStream in = Files.newInputStream(f)) { return m.readValue(in, type); }
    }

    /** {@code value} written to {@code f} by {@code w}, the file made or replaced. */
    public static void write(ObjectWriter w, Path f, Object value) throws IOException {
        try (OutputStream out = Files.newOutputStream(f)) { w.writeValue(out, value); }
    }

    /** The same, by a mapper's own writer. */
    public static void write(ObjectMapper m, Path f, Object value) throws IOException { write(m.writer(), f, value); }
}
