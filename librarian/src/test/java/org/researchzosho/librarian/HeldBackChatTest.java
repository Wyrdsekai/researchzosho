package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The chat shows a held-back entry to the person and keeps it out of the model's conversation (2026-12-15). Stand-ins only: the library of
 * {@link HeldBackTest}, two reports about garden tools, the second's ledger line SAYING its run let in {@code explicit}. The first test was
 * written before the change and pins an ordinary entry in every path: the command that reads it, what the conversation keeps of it, what
 * the page shows, what the model is sent next, and the line that says a run is done.
 */
class HeldBackChatTest {
    static final ObjectMapper M = new ObjectMapper();
    static final long NOW = 1_800_000_000_000L;

    @TempDir Path home;
    private String realHome;
    @BeforeEach void before() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); HeldBack.forget(); }
    @AfterEach void after() { System.setProperty("user.home", realHome); Config.invalidate(); HeldBack.forget(); }

    static ChatCommands.Front front(Librarian.Session s) {
        return new ChatCommands.Front() {
            @Override public Librarian.Session session() { return s; }
            @Override public String open() { return s.id; }
            @Override public Librarian.Session resume(String id) { return s; }
        };
    }

    /** A finished research run's record, as the job ledger keeps it, that filed {@code report}. */
    static ObjectNode done(String job, String report) {
        ObjectNode j = RunProgressTest.job("done", "filing", 8, 8, 1, 1500, 0);
        j.put("job_id", job).put("ended_at", Instant.ofEpochMilli(NOW - 60_000).toString()).put("investigation", report);
        return j;
    }

    @Test
    void anOrdinaryEntryIsReadIntoTheChatAndTheConversationAsBefore(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        Librarian.Session s = Librarian.Session.open(store);
        String typed = "/read " + h.s().one();
        String read = ChatCommands.reply(store, Librarian.person(), "web:" + s.id, typed, false, front(s));
        assertTrue(read.startsWith("Which garden tools last longest?  [" + h.s().one() + "]\n\n## Question"), read);
        assertTrue(read.contains("steel spades last for decades"), read);
        Pages.chatReplied(s, typed, read);
        assertEquals(2, s.messages().size());
        assertEquals(typed, s.messages().get(0).path("content").asText(), "the person's words kept as typed");
        assertEquals(read, s.messages().get(1).path("content").asText(), "and the reply as shown");
        assertTrue(Pages.transcript(store, s, 100).contains("steel spades last for decades"), "the page shows it");
        String sent = new Librarian(store, LibrarianChatTest.scripted(List.of(LibrarianChatTest.say("ok")), new ArrayList<ArrayNode>()), Librarian.person(), s).context().toString();
        assertTrue(sent.contains("steel spades last for decades") && sent.contains(h.s().one()), "and the model's next turn carries it, as before");
        String notice = s.told("J-0001", RunProgress.of(done("J-0001", h.s().one()), NOW));
        assertEquals("Research run J-0001 is done after 24 min. Its report is [" + h.s().one() + "]. Say \"show it\" to read the answer. " + Librarian.Session.NEXT_CONVERSATION, notice);
        assertEquals(notice, s.messages().get(2).path("content").asText());
    }

    static final String WORDS = "ash handles crack in the rain";   // the held report's own words: never in what the model is sent

    @Test
    void theWebChatShowsTheHeldReportToThePersonAndTheModelGetsOneLineNowAndAfterAResume(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        Librarian.Session s = Librarian.Session.open(store);
        String typed = "/read " + h.s().two();
        String read = ChatCommands.reply(store, Librarian.person(), "web:" + s.id, typed, false, front(s));
        assertTrue(read.startsWith(ChatCommands.HELD_SHOWN + "\n\n") && read.contains(WORDS), "the person sees it: " + read);
        Pages.chatReplied(s, typed, read);
        assertEquals("/read I-0002", s.messages().get(0).path("content").asText(), "the conversation keeps its number, not the question's words");
        assertEquals("The library showed I-0002 to the person. It is held back from this conversation, because the run that filed it let in explicit; nothing of it is here.", s.messages().get(1).path("content").asText());
        String page = Pages.transcript(store, s, 100, false, true);   // drawn for the person who keeps the library
        assertTrue(page.contains(WORDS) && page.contains(h.s().two()), "the page shows the person what they typed and saw");
        // anyone else looking at the conversation is drawn the line it keeps, and none of what the person saw
        String other = Pages.transcript(store, s, 100, false, false);
        assertFalse(other.contains(WORDS), "another viewer of the page is not drawn the held report");
        assertTrue(other.contains("held back"), "but the line that stands in its place");
        List<ArrayNode> sent = new ArrayList<>();
        new Librarian(store, LibrarianChatTest.scripted(List.of(LibrarianChatTest.say("Noted.")), sent), Librarian.person(), s).say("thanks");
        String next = sent.toString();
        assertTrue(next.contains("held back from this conversation"), "the next turn's request holds the one line: " + next);
        assertFalse(next.contains(WORDS) || next.contains(h.s().two()) || next.contains(HeldBack.SHOWN), "and none of the report, its question's words or the field: " + next);
        Librarian.Session again = Librarian.Session.resume(store, s.id);
        List<ArrayNode> resumed = new ArrayList<>();
        new Librarian(store, LibrarianChatTest.scripted(List.of(LibrarianChatTest.say("Yes.")), resumed), Librarian.person(), again).say("and then?");
        assertFalse(resumed.toString().contains(WORDS), "a saved and resumed conversation sends none of it");
        assertTrue(Pages.transcript(store, again, 100, false, true).contains(WORDS), "and still shows it to the person");
        String byNumber = ChatCommands.reply(store, Librarian.person(), "web:" + s.id, "/read I-0002", false, front(s));
        assertTrue(byNumber.contains(WORDS), "its number alone opens it, as the notice tells the person to type");
        ChatCommands.takeHeld();
    }

    @Test
    void theTerminalChatShowsItAndKeepsNothingOfItAndTheSharedDoorIsNotShownIt(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        Librarian.Session s = Librarian.Session.open(store);
        String read = ChatCommands.reply(store, Librarian.person(), "terminal", "/read https://tools.example/handles", false, front(s));
        assertTrue(read.startsWith(ChatCommands.HELD_SHOWN) && read.contains("ash handles crack when garden tools"), "a held page, shown at the terminal: " + read);
        assertTrue(s.messages().isEmpty(), "the terminal keeps no command in the conversation, as before");
        ChatCommands.takeHeld();
        Patrons.set(store, "did:key:reader", "A reader", Patrons.Level.read);
        Patrons.Patron reader = new Patrons.Patron("did:key:reader", "A reader", "door");
        String shared;
        try { shared = ChatCommands.reply(store, reader, "web:" + s.id, "/read " + h.s().two(), false, front(s)); } catch (ProtocolError refused) { shared = refused.getMessage(); }
        assertTrue(shared.contains("is held back") && !shared.contains(WORDS), "someone through the shared door is not shown it: " + shared);
        assertEquals(null, ChatCommands.takeHeld());
        String phone = Pages.phoneCommand("/read " + h.s().two());
        assertTrue(phone != null && !phone.contains(WORDS), "the phone takes no /read, as before: " + phone);
    }

    @Test
    void aHeldRunsNoticeNamesItsNumberAndTheCommandAndNothingOfItsQuestion(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        Librarian.Session s = Librarian.Session.open(h.store());
        String notice = s.told("J-0002", RunProgress.of(done("J-0002", h.s().two()), NOW));
        assertEquals("Research run J-0002 is done after 24 min. Its report I-0002 is held back from this conversation: its run let in explicit material. Type /read I-0002 to see it here; the chat's model does not see it.", notice);
        assertFalse(s.messages().get(0).toString().contains("outdoors"), "nothing of the question's words in what the conversation keeps");
    }
}
