package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a conversation leaves in the library's files (2026-12-06): a deleted conversation's turn lines keep fixed words, counts, the
 * library's own ids and times, and no word the person typed; and a message written again at the moment another turn adds one loses
 * neither.
 */
class ChatTurnRecordsTest {
    static final ObjectMapper M = new ObjectMapper();

    /** A turn's line with every field the chat writes on one ({@link Librarian#record}), each with words of the person's where it can hold them. */
    static ObjectNode everyField(String session) throws Exception {
        return (ObjectNode) M.readTree("{\"at\":\"2026-12-06T10:00:00Z\",\"session\":\"" + session + "\",\"patron\":\"person\","
                + "\"words\":\"Where does Orin Zatkin live? My address is 12 Hollow Lane\",\"tools\":[\"library_research\",\"web_fetch\"],\"unbacked\":2,\"ms\":1500,"
                + "\"declined\":true,\"go\":\"slash\","
                + "\"done_unasked\":[\"library_research question=\\\"Where does Orin Zatkin live?\\\"\",\"library_settings name=reach value=\\\"zatkin.example\\\"\"],"
                + "\"decline_unsure\":[{\"seat\":\"chat\",\"p_yes\":0.55,\"by\":\"judge\",\"step\":\"answer a person's message: Where does Orin Zatkin live?\",\"bar\":\"ordinary\",\"reply\":\"I would rather not say where Orin Zatkin lives.\"}],"
                + "\"table\":\"8\",\"picture\":{\"ended\":\"taken\",\"kept\":\"F-0012-a-photo\"},"
                + "\"" + Librarian.REFUSED + "\":[{\"tool\":\"web_fetch\",\"host\":\"zatkin-home.example\",\"rule\":\"named\"}]}");
    }

    @Test void aDeletedConversationsTurnLinesKeepNoWordThePersonTyped(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path f = Librarian.turnsFile(store); Files.createDirectories(f.getParent());
        String gone = "C-2026-12-06-10-00-00", kept = "C-2026-12-06-11-00-00";
        Files.writeString(f, everyField(gone) + "\n" + everyField(kept) + "\n", StandardCharsets.UTF_8);
        // and a line the chat's own writer makes for the same conversation
        Librarian.Session s = Librarian.Session.open(store);
        new Librarian(store, null, Librarian.person(), s).record("Where does Orin Zatkin live?", List.of("library_search"), 0, 900);
        Librarian.Session.forgetWords(store, gone, null);
        Librarian.Session.forgetWords(store, s.id, null);
        List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        assertEquals(3, lines.size());
        assertEquals("{\"at\":\"2026-12-06T10:00:00Z\",\"session\":\"" + gone + "\",\"patron\":\"person\",\"tools\":[\"library_research\",\"web_fetch\"],\"unbacked\":2,\"ms\":1500,"
                + "\"declined\":true,\"go\":\"slash\",\"done_unasked\":[\"library_research\",\"library_settings\"],\"table\":\"8\","
                + "\"" + Librarian.REFUSED + "\":[{\"tool\":\"web_fetch\",\"rule\":\"named\"}]}", lines.get(0), "fixed words, counts, the library's own ids and times");
        for (String typed : List.of("Zatkin", "Hollow Lane", "zatkin.example", "zatkin-home.example", "rather not say")) assertFalse(lines.get(0).contains(typed) || lines.get(2).contains(typed), typed + ": " + lines);
        assertEquals(everyField(kept).toString(), lines.get(1), "another conversation's line is untouched");
        JsonNode own = M.readTree(lines.get(2));
        assertFalse(own.has("words"), own.toString()); assertEquals("library_search", own.path("tools").get(0).asText()); assertEquals(900, own.path("ms").asInt());
        // a second deletion finds nothing more to take off, and writes nothing
        Librarian.Session.forgetWords(store, gone, null);
        assertEquals(lines, Files.readAllLines(f, StandardCharsets.UTF_8));
    }

    @Test void aMessageAddedWhileAnotherIsWrittenAgainIsKept(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Librarian.Session s = Librarian.Session.open(store);
        ObjectNode asked = M.createObjectNode().put("role", "user").put("content", "How does the pin-and-slot mechanism work?");
        ObjectNode reply = M.createObjectNode().put("role", "assistant").put("content", "A pin rides in a slot.");
        s.append(asked); s.append(reply);
        Librarian.Session other = Librarian.Session.resume(store, s.id);   // another turn of the same conversation, as another request holds it
        ObjectNode next = M.createObjectNode().put("role", "user").put("content", "And the dials?");
        CountDownLatch read = new CountDownLatch(1), adding = new CountDownLatch(1), added = new CountDownLatch(1);
        Throwable[] failed = {null};
        Thread second = new Thread(() -> {
            try { read.await(); adding.countDown(); other.append(next); added.countDown(); }
            catch (Throwable t) { failed[0] = t; adding.countDown(); }
        });
        // the moment between amend's read and its write: the other turn adds its message then; under the guard its write waits for amend's,
        // so the wait for "added" runs to its bound and amend writes first
        Librarian.Session.BETWEEN_READ_AND_WRITE = () -> {
            read.countDown();
            try { adding.await(); added.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        try {
            second.start();
            String was = reply.toString();
            reply.put("content", "A pin rides in a slot.\n\n![the gearing](/images/abc.png)");
            s.amend(was, reply);
            second.join();
        } finally { Librarian.Session.BETWEEN_READ_AND_WRITE = null; }
        assertNull(failed[0]);
        List<String> lines = Files.readAllLines(s.file, StandardCharsets.UTF_8);
        assertEquals(List.of(asked.toString(), reply.toString(), next.toString()), lines, "the message written again, and the one added at that moment: no line lost");
    }
}
