package org.researchzosho.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.LibraryStore;
import org.researchzosho.librarian.Patrons;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every tool has a title and the four labels MCP defines (2026-12-05): in its listing, the title a person reads (a few plain words, not
 * the tool's name again) and {@code annotations} with readOnlyHint, destructiveHint, idempotentHint and openWorldHint each stated, never
 * left to a client's default. {@link McpServer#LABELS} has a row for every tool and none for a tool that is not there, so a tool added
 * without its row fails here. A dozen tools' labels are pinned by what they do, three of them by doing it.
 */
class McpToolLabelsTest {
    static final ObjectMapper M = new ObjectMapper();
    static final List<String> HINTS = List.of("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint");

    @Test
    void everyToolHasATitleAndAllFourLabelsAndTheTableHasARowForEachToolAndNoOther() {
        Set<String> listed = new TreeSet<>(), rows = new TreeSet<>(McpServer.LABELS.keySet());
        List<String> faults = new ArrayList<>();
        for (JsonNode t : McpServer.allTools()) {
            String name = t.path("name").asText();
            listed.add(name);
            String title = t.path("title").asText("");
            String bare = name.substring("library_".length()).replace('_', ' ');
            if (title.isBlank()) { faults.add(name + ": no title"); continue; }
            if (title.contains("library_") || title.toLowerCase(Locale.ROOT).equals(bare) || title.toLowerCase(Locale.ROOT).equals("library " + bare)) faults.add(name + ": its title is its name again: " + title);
            if (title.length() > 48) faults.add(name + ": a title is a few words: " + title);
            JsonNode a = t.path("annotations");
            if (!a.isObject()) { faults.add(name + ": no annotations"); continue; }
            for (String h : HINTS) if (!a.path(h).isBoolean()) faults.add(name + ": " + h + " is not stated");
            if (!title.equals(a.path("title").asText())) faults.add(name + ": the labels' title is not the tool's");
            Set<String> keys = new TreeSet<>(); a.fieldNames().forEachRemaining(keys::add);
            if (!keys.equals(new TreeSet<>(List.of("title", "readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint")))) faults.add(name + ": the labels are " + keys);
            if (a.path("readOnlyHint").asBoolean() && a.path("destructiveHint").asBoolean()) faults.add(name + ": a tool that only reads deletes nothing");
            if (a.path("readOnlyHint").asBoolean() && !a.path("idempotentHint").asBoolean()) faults.add(name + ": a tool that only reads changes nothing more when asked again");
        }
        assertEquals(List.of(), faults);
        assertEquals(listed, rows, "a row for every tool listed, and none for a tool that is not");
        assertEquals(73, listed.size(), "72 and library_job_stop");
        // the titles are told apart: a person picks one from a list of them
        Set<String> titles = new TreeSet<>();
        for (McpServer.Label l : McpServer.LABELS.values()) assertTrue(titles.add(l.title()), "two tools are titled " + l.title());
    }

    /** name → readOnly, destructive, idempotent, openWorld, and why, as the tool's code does it. */
    static final Map<String, Object[]> PINNED = Map.ofEntries(
            Map.entry("library_quick", new Object[]{true, false, true, true, "keeps nothing on the shelves, and searches the web and asks the model"}),
            Map.entry("library_verify", new Object[]{true, false, true, true, "keeps nothing, and reads the pages a draft cites"}),
            Map.entry("library_research", new Object[]{false, false, false, true, "files a run, and another once the first has ended; the run reads the web"}),
            Map.entry("library_remove", new Object[]{false, true, true, false, "deletes for good; a second call finds nothing to delete"}),
            Map.entry("library_settings", new Object[]{false, true, true, true, "set replaces a value; check asks the outside services"}),
            Map.entry("library_serials", new Object[]{false, true, true, false, "add of the same search twice keeps one"}),
            Map.entry("library_search", new Object[]{true, false, true, false, "reads the library alone"}),
            Map.entry("library_map", new Object[]{true, false, true, false, "reads the graph alone"}),
            Map.entry("library_get", new Object[]{true, false, true, true, "reads, and with in has the model translate"}),
            Map.entry("library_ask", new Object[]{false, false, false, true, "files a question it holds nothing on, bumps it when asked again; other libraries"}),
            Map.entry("library_submit", new Object[]{false, false, false, true, "a new draft claim each call; its sources looked up outside"}),
            Map.entry("library_access", new Object[]{false, true, false, false, "revokes and removes; a new key each call"}),
            Map.entry("library_job", new Object[]{false, true, true, true, "stop ends a run; a stopped run stopped again stays as it is"}),
            Map.entry("library_share", new Object[]{false, true, true, true, "turns a public tunnel on or off"}),
            Map.entry("library_frontier", new Object[]{false, true, false, false, "add appends each call; tidy deletes"}));

    @Test
    void aDozenToolsAreLabelledByWhatTheyDo() {
        List<String> faults = new ArrayList<>();
        for (JsonNode t : McpServer.allTools()) {
            Object[] want = PINNED.get(t.path("name").asText());
            if (want == null) continue;
            JsonNode a = t.path("annotations");
            for (int i = 0; i < 4; i++) if (a.path(HINTS.get(i)).asBoolean() != (Boolean) want[i]) faults.add(t.path("name").asText() + " " + HINTS.get(i) + " should be " + want[i] + ": " + want[4]);
        }
        assertEquals(List.of(), faults);
        assertTrue(PINNED.size() >= 12);
    }

    // ---- three of them by doing it, on a library in a temporary home: no network, no model

    static final String REAL_HOME = System.getProperty("user.home");
    LibraryStore store;

    @BeforeEach void point(@TempDir Path tmp) throws Exception {
        System.setProperty("user.home", tmp.toString());
        store = new LibraryStore(tmp.resolve("researchzosho-library")); store.init();
        Patrons.set(LibraryStore.open(), "did:key:zWriter", "A writer", Patrons.Level.write);
    }
    @AfterEach void restore() { System.setProperty("user.home", REAL_HOME); }

    static JsonNode call(String name, String argsJson) throws Exception {
        ObjectNode args = (ObjectNode) M.readTree(argsJson);
        args.putObject("patron").put("did", "did:key:zWriter").put("name", "A writer").put("runtime", "test");
        ObjectNode params = M.createObjectNode(); params.put("name", name); params.set("arguments", args);
        JsonNode r = McpServer.handle("tools/call", params);
        return r.get("structuredContent");
    }

    static JsonNode labels(String name) { for (JsonNode t : McpServer.allTools()) if (t.path("name").asText().equals(name)) return t.path("annotations"); throw new AssertionError(name); }

    String frontier() throws Exception { return Files.exists(store.frontierFile()) ? Files.readString(store.frontierFile(), StandardCharsets.UTF_8) : ""; }

    @Test
    void askingTheLibraryWhatItDoesNotHoldFilesTheQuestionSoItIsNotReadOnlyNorIdempotent() throws Exception {
        String before = frontier();
        JsonNode r = call("library_ask", "{\"question\":\"Which mills along the canal were driven by water before 1850?\",\"peers\":\"none\"}");
        assertTrue(r.path("holds_nothing").asBoolean(), r.toString());
        String once = frontier();
        assertNotEquals(before, once, "the question was filed on the open questions");
        call("library_ask", "{\"question\":\"Which mills along the canal were driven by water before 1850?\",\"peers\":\"none\"}");
        assertNotEquals(once, frontier(), "asked again, its count went up");
        assertFalse(labels("library_ask").path("readOnlyHint").asBoolean());
        assertFalse(labels("library_ask").path("idempotentHint").asBoolean());
        assertFalse(labels("library_ask").path("destructiveHint").asBoolean(), "it adds, or counts one more; it deletes nothing");
    }

    @Test
    void aKeptSearchAddedTwiceIsOneSoTheWriteIsIdempotent() throws Exception {
        call("library_serials", "{\"op\":\"add\",\"name\":\"canal-mills\",\"query\":\"canal water mills\",\"every_days\":7}");
        JsonNode once = call("library_serials", "{\"op\":\"list\"}");
        call("library_serials", "{\"op\":\"add\",\"name\":\"canal-mills\",\"query\":\"canal water mills\",\"every_days\":7}");
        JsonNode twice = call("library_serials", "{\"op\":\"list\"}");
        assertEquals(once.toString().replaceAll("\"(updated|last_updated|at)\":\"[^\"]*\"", ""), twice.toString().replaceAll("\"(updated|last_updated|at)\":\"[^\"]*\"", ""), "the second add left the list as the first did");
        assertFalse(labels("library_serials").path("readOnlyHint").asBoolean());
        assertTrue(labels("library_serials").path("idempotentHint").asBoolean());
    }

    @Test
    void anOpenQuestionAddedTwiceIsTwoLinesAndTidyDeletesOneSoTheQueueIsNeitherIdempotentNorAdditive() throws Exception {
        call("library_frontier", "{\"op\":\"add\",\"question\":\"Who kept the lock at the third basin in 1840?\"}");
        call("library_frontier", "{\"op\":\"add\",\"question\":\"Who kept the lock at the third basin in 1840?\"}");
        String two = frontier();
        assertEquals(2, two.split("Who kept the lock at the third basin in 1840\\?", -1).length - 1, two);
        call("library_frontier", "{\"op\":\"tidy\"}");
        String tidied = frontier();
        assertEquals(1, tidied.split("Who kept the lock at the third basin in 1840\\?", -1).length - 1, "tidy deleted the second line: " + tidied);
        assertFalse(labels("library_frontier").path("idempotentHint").asBoolean());
        assertTrue(labels("library_frontier").path("destructiveHint").asBoolean());
    }
}
