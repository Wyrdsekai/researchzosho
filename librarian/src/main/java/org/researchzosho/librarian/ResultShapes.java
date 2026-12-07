package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The published shape of the results an agent waits on (2026-12-05): one JSON Schema for {@code library_quick} and one for
 * {@code library_verify}, as the library answers today. They are resources of this module ({@code schemas/<tool>.json} beside this class)
 * and the same files are in {@code docs/public/schemas/} for people; a test keeps the two identical, and checks that every result the two
 * calls give in their tests' scenes conforms, so a field renamed or dropped in the code fails there instead of reaching an agent.
 *
 * <p>Each schema marks as required what every result carries, describes every field, and allows further fields: an addition does not
 * change the contract. It uses only the keywords that mean the same in every JSON Schema draft (type, properties, required, items, enum,
 * title, description), so it names none.
 */
public final class ResultShapes {
    private ResultShapes() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The tools whose result has a published shape. */
    public static final List<String> TOOLS = List.of("library_quick", "library_verify");

    private static final Map<String, ObjectNode> READ = new ConcurrentHashMap<>();

    /**
     * The JSON Schema of the result of {@code tool} ({@code library_quick} or {@code library_verify}), a copy of its own that the caller may
     * change; null for any other tool, which has no published shape.
     */
    public static ObjectNode of(String tool) {
        if (tool == null || !TOOLS.contains(tool)) return null;
        return READ.computeIfAbsent(tool, ResultShapes::read).deepCopy();
    }

    /** The resource's own bytes, as the program reads them; null for a tool with no published shape. */
    static byte[] bytes(String tool) {
        if (tool == null || !TOOLS.contains(tool)) return null;
        try (InputStream in = ResultShapes.class.getResourceAsStream("schemas/" + tool + ".json")) {
            if (in == null) throw new IllegalStateException("The schema of " + tool + " is missing from the program (schemas/" + tool + ".json beside ResultShapes).");
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ObjectNode read(String tool) {
        try {
            return (ObjectNode) M.readTree(bytes(tool));
        } catch (IOException e) {
            throw new UncheckedIOException("The schema of " + tool + " could not be read", e);
        }
    }
}
