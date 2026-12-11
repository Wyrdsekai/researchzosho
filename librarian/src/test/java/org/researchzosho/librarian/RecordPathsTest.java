package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.files.Layer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The paths a library's records keep (stage 1 of the file layer): what this version writes is, byte for byte, the absolute text the
 * released versions write, because a version a person goes back to ({@code update back}) reads it with {@code Path.of} and resumes the
 * work there; and what it reads takes both that form and a form relative to the library's root. One kind of record each.
 */
class RecordPathsTest {
    static final ObjectMapper M = new ObjectMapper();

    /** The text a released version writes for a place: its absolute, normalized form. */
    static String released(Path p) { return p.toAbsolutePath().normalize().toString(); }

    @Test
    void aTranslationsKeptOutputIsTheReleasedTextAndReadsBackInBothForms(@TempDir Path tmp) throws IOException {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path out = store.root().resolve("catalog").resolve("exports").resolve("t.pdf");
        try (Checkpoint cp = Checkpoint.open(store, "J-0001", "translate", "b")) {
            Path chosen = Translation.keptPath(store.root(), cp, "output", () -> out);
            assertTrue(Layer.same(out, chosen));
            assertEquals(released(tmp.resolve("lib").resolve("catalog").resolve("exports").resolve("t.pdf")), cp.get("output").asText(), "the checkpoint holds what 0.8.7 writes");
            for (String form : new String[]{released(tmp.resolve("lib").resolve("catalog").resolve("exports").resolve("t.pdf")), "catalog/exports/t.pdf"}) {
                cp.put("output", M.getNodeFactory().textNode(form));
                Path back = Translation.keptPath(store.root(), cp, "output", () -> { throw new AssertionError("chosen again: " + form); });
                assertTrue(Layer.same(back, out), form);
                assertEquals(Layer.wrapped(store.root()), Layer.wrapped(back), "read through the library's layer when it has one: " + form);
            }
        }
    }

    @Test
    void aComicsCutPiecesAreTheHelpersTextAndReadBackInBothForms(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path page = Files.write(Files.createDirectories(tmp.resolve("comic")).resolve("01.png"), new byte[]{1, 2, 3}, StandardOpenOption.CREATE_NEW);
        Path work = store.root().resolve("catalog").resolve("jobs").resolve("work").resolve("J-0002").resolve("comic");
        String[] said = new String[1];
        ComicHelper.Reader reader = new CutOnly(o -> {
            Path piece = o.resolve("02_001.png");
            Files.createDirectories(o);
            Files.write(piece, new byte[]{4});
            said[0] = o.toString() + "/02_001.png";   // the helper's own text, as it answers
            ObjectNode r = M.createObjectNode().put("strip", true).put("width", 10).put("height", 20);
            r.putArray("pieces").addObject().put("file", said[0]).put("top", 0).put("height", 20);
            r.putArray("cut_through");
            return r;
        });
        ComicPages.Volume volume = new ComicPages.Volume("comic", List.of(new ComicPages.Page(1, "01.png", page, 1, 1, 0)), List.of());
        try (Checkpoint cp = Checkpoint.open(store, "J-0002", "translate", "b")) {
            ComicTranslation.cut(volume, reader, cp, work, x -> { }, () -> false, "quick");
            String key = "comic-cut|" + ComicPages.sha(page);
            assertEquals(said[0], cp.get(key).path("pieces").path(0).path("file").asText(), "the checkpoint holds the helper's text, as 0.8.7 keeps it");
            String abs = released(Path.of(said[0])), rel = "cut/p0001/02_001.png";
            for (String form : new String[]{abs, rel}) {
                ObjectNode kept = ((ObjectNode) cp.get(key)).deepCopy();
                ((ObjectNode) kept.path("pieces").path(0)).put("file", form);
                cp.put(key, kept);
                ComicTranslation.Cut again = ComicTranslation.cut(volume, new CutOnly(o -> { throw new AssertionError("cut again: " + form); }), cp, work, x -> { }, () -> false, "quick");
                Path piece = again.pages().get(0).file();
                assertTrue(Layer.same(piece, Path.of(abs)), form + " -> " + piece);
                assertEquals(Layer.wrapped(store.root()), Layer.wrapped(piece), "read through the library's layer when it has one: " + form);
            }
        }
    }

    @Test
    void aTranslationJobsDocumentIsTheReleasedTextAndReadsBackInBothForms(@TempDir Path tmp) throws IOException {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path doc = store.root().resolve("catalog").resolve("translations").resolve("in").resolve("letter.md");
        Files.createDirectories(doc.getParent());
        Files.writeString(doc, "# A letter\n\nDear Ann.\n", StandardCharsets.UTF_8);
        ObjectNode a = Translation.args(doc, "letter.md", "fr", "", "quick", null, "", "chat");
        String abs = released(tmp.resolve("lib").resolve("catalog").resolve("translations").resolve("in").resolve("letter.md"));
        assertEquals(abs, a.path("path").asText(), "the job's record holds what 0.8.7 writes");
        ObjectNode job = M.createObjectNode(); job.set("args", a);
        String basis = Translation.basis(store, job);
        a.put("path", "catalog/translations/in/letter.md");
        assertEquals(basis, Translation.basis(store, job), "the relative form reads the same document");
        a.put("path", abs);
        assertEquals(basis, Translation.basis(store, job), "and the absolute form");
    }

    @Test
    void aConversationsAttachedFileIsTheReleasedTextAndReadsBackInBothForms(@TempDir Path tmp) throws IOException {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path upload = Files.writeString(Files.createDirectories(tmp.resolve("upload")).resolve("letter.md"), "a letter", StandardCharsets.UTF_8);
        Path kept = Translation.keepCopy(store, upload, "letter.md");   // the copy a chat keeps of a file to translate; the chat writes its text
        String abs = released(tmp.resolve("lib").resolve("catalog").resolve("translations").resolve("in").resolve("letter.md"));
        assertEquals(abs, kept.toString(), "the attachment's path is the text 0.8.7 writes");
        Path file = Files.createDirectories(tmp.resolve("chats")).resolve("s1.jsonl");
        for (String form : new String[]{abs, "catalog/translations/in/letter.md"}) {
            Librarian.Session session = new Librarian.Session("s1", file);
            ObjectNode m = M.createObjectNode(); m.putObject("att").put("name", "letter.md").put("path", form);
            session.messages.add(m);
            assertTrue(TranslateTurn.fileInConversation(store, session), "a file attached earlier is found: " + form);
        }
    }

    /** A comic reader that only cuts: what each cut answers is the test's. */
    static final class CutOnly implements ComicHelper.Reader {
        interface Cut { JsonNode at(Path out) throws IOException; }
        final Cut cut;
        CutOnly(Cut cut) { this.cut = cut; }
        @Override public JsonNode script(List<Path> images) { throw new UnsupportedOperationException(); }
        @Override public JsonNode read(Path image, String language, String order) { throw new UnsupportedOperationException(); }
        @Override public JsonNode cut(Path image, Path out) throws IOException { return cut.at(out); }
        @Override public void join(List<ComicHelper.Piece> pieces, int width, int height, Path out) { throw new UnsupportedOperationException(); }
        @Override public JsonNode set(Path image, JsonNode page, ObjectNode texts, String script, List<String> keep, Path out) { throw new UnsupportedOperationException(); }
        @Override public void picture(Path image, List<Map.Entry<String, double[]>> boxes, Path out) { throw new UnsupportedOperationException(); }
        @Override public String loaded() { return ""; }
        @Override public void abort() { }
        @Override public void close() { }
    }
}
