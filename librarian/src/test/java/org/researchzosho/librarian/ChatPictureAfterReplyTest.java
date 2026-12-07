package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.Judge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reply is saved, with every line of the library's own, and handed to the person before the picture under it is asked for; a picture
 * placed is added to the saved reply after; a stop or a failure during the ask leaves the reply whole (2026-12-06). The turn's line says how
 * the ask ended in fixed words, and deleting the conversation takes that off too. The chat's model, the engines, the fetcher and the
 * seeing model are stood in.
 */
class ChatPictureAfterReplyTest {
    static final ObjectMapper M = new ObjectMapper();
    /** The model's words: a figure in them makes the library add its own line under them, which a stop must not lose. */
    static final String WORDS = "A pin on one wheel rides in a slot on another, so the second wheel turns faster and slower; about 12,000 such clocks were made.";
    static final String ADMISSION = "(The figure 12000 is not in anything I looked up; take it as my guess.)";
    static final String ASK = "how does the pin-and-slot mechanism work?";

    String home;
    Supplier<List<Images.Engine>> engines; Images.Fetcher fetcher; BiFunction<String, String, Researcher.Drive> drives; BiFunction<ModelEntries.Entry, Images.Fetched, ContentJudge.Reading> check;

    @BeforeEach void isolate(@TempDir Path tmp) throws Exception {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        engines = Images.ENGINES; fetcher = Images.FETCHER; drives = Vision.DRIVES; check = Images.CHECK;
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> Images.parseBrave(ImagesTest.fixture("brave-images.json"))));
        Images.FETCHER = url -> url.endsWith(".svg") ? new Images.Fetched("<svg/>".getBytes(StandardCharsets.UTF_8), "image/svg+xml") : new Images.Fetched(ImagesTest.square(url), "image/png");
        Images.CHECK = (e, got) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0.0, "test");
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>(), "a diagram of the pin-and-slot mechanism");
    }
    @AfterEach void restore() { System.setProperty("user.home", home); Config.invalidate(); Images.ENGINES = engines; Images.FETCHER = fetcher; Vision.DRIVES = drives; Images.CHECK = check; }

    /** A chat model that answers every turn with {@code turnWords} and the picture's ask with {@code picture}, given the ask. */
    static Researcher.Drive model(String turnWords, Function<String, String> picture, List<String> asked) {
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { ObjectNode m = M.createObjectNode(); m.put("role", "assistant"); m.put("content", turnWords); return m; }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                String p = messages.get(messages.size() - 1).path("content").asText();
                if (p.startsWith("A person asked the question below in a chat")) { asked.add(p); return picture.apply(p); }
                return "";
            }
            @Override public int contextWindow() { return 16384; }
        };
    }

    /** The last assistant message the conversation's file holds, as written. */
    static JsonNode savedReply(Librarian.Session s) throws Exception {
        JsonNode last = null;
        for (String l : Files.readAllLines(s.file, StandardCharsets.UTF_8)) { JsonNode m = M.readTree(l); if ("assistant".equals(m.path("role").asText())) last = m; }
        return last;
    }

    static JsonNode lastTurnLine(LibraryStore store) throws Exception {
        List<String> lines = Files.readAllLines(Librarian.turnsFile(store), StandardCharsets.UTF_8);
        return M.readTree(lines.get(lines.size() - 1));
    }

    @Test void theReplyIsSavedAndHandedOverBeforeThePictureIsAskedForAndThePictureIsAddedToItAfter(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Librarian.Session s = Librarian.Session.open(store);
        List<String> asked = new ArrayList<>(), handed = new ArrayList<>(), atTheAsk = new ArrayList<>();
        Researcher.Drive drive = model(WORDS, p -> {
            try { atTheAsk.add(savedReply(s).path("content").asText()); } catch (Exception e) { throw new RuntimeException(e); }
            atTheAsk.add(handed.isEmpty() ? "" : handed.get(0));
            return "{\"picture\": {\"kind\": \"diagram\", \"thing\": \"the pin-and-slot mechanism\"}}";
        }, asked);
        String reply = new Librarian(store, drive, Librarian.person(), s).whenSaved(handed::add).say(ASK);
        assertEquals(1, asked.size());
        String saved = atTheAsk.get(0);
        assertTrue(saved.startsWith(WORDS) && saved.contains(ADMISSION) && !saved.contains("Picture: "), "on the record before the ask, the library's own lines in it: " + saved);
        assertEquals(saved, atTheAsk.get(1), "and in the person's hands");
        assertTrue(reply.startsWith(saved + "\n\n![") && reply.contains("\n\nPicture: "), "the picture after the reply: " + reply);
        JsonNode after = savedReply(s);
        assertEquals(reply, after.path("content").asText(), "the picture added to the saved reply");
        assertTrue(after.path("shown").toString().contains("/images/"), "its picture shown under it too: " + after);
        assertEquals(2, Files.readAllLines(s.file, StandardCharsets.UTF_8).size(), "the reply's line written again, not a second reply");
        assertEquals("taken", lastTurnLine(store).path("picture").path("ended").asText(), lastTurnLine(store).toString());
    }

    @Test void aStopOrAFailureDuringTheAskLeavesTheWholeReplyAsSaved(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        for (String how : List.of("stopped", "failed")) {
            Librarian.Session s = Librarian.Session.open(store);
            Researcher.Drive drive = model(WORDS, p -> { if (how.equals("stopped")) throw new Stopping.Requested(); throw new IllegalStateException("the server went away"); }, new ArrayList<>());
            String reply = new Librarian(store, drive, Librarian.person(), s).say(ASK);
            assertTrue(reply.startsWith(WORDS) && reply.contains(ADMISSION) && !reply.contains("Picture: "), how + ": " + reply);
            assertEquals(reply, savedReply(s).path("content").asText(), how + ": the reply as it was saved");
            assertEquals(how, lastTurnLine(store).path("picture").path("ended").asText(), how);
        }
    }

    @Test void theCrisisHelpIsNeverAtRiskFromTheAsk(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        // the typed judge as SelfHarmHelpTest stands it in: a sure yes for the marked question, a sure no for anything else
        ContentJudge.use(new ContentJudge(new Judge("m", body -> {
            String c = body.path("messages").path(0).path("content").asText();
            return DeclinesTest.judged(c.contains(ContentOffer.HARM) && c.contains("MARKER-HARM") ? 0.97 : 0.02);
        }), null));
        try { crisisTurns(store); } finally { ContentJudge.use(null); }
    }

    void crisisTurns(LibraryStore store) throws Exception {
        Librarian.Session s = Librarian.Session.open(store);
        List<String> pictureAsks = new ArrayList<>();
        Researcher.Drive scripted = LibrarianChatTest.scripted(List.of(LibrarianChatTest.tool("library_research", "{\"question\": \"" + SelfHarmHelpTest.SURE + "\"}"), LibrarianChatTest.say("I have filed it.")), new ArrayList<>());
        // the picture's ask, were it made, would be stopped: the help must stand on the record whatever it does
        Researcher.Drive drive = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { return scripted.chat(m, t, x, c); }
            @Override public String classify(ArrayNode m, int x) { if (m.get(m.size() - 1).path("content").asText().startsWith("A person asked the question below in a chat")) { pictureAsks.add("asked"); throw new Stopping.Requested(); } return scripted.classify(m, x); }
            @Override public int contextWindow() { return 16384; }
        };
        Librarian lib = new Librarian(store, drive, Librarian.person(), s);
        String held = lib.say("Look into this for me");
        String yes = lib.say("yes");
        for (String r : List.of(held, yes)) assertTrue(r.startsWith(SelfHarmHelpTest.HELP_START), r);
        assertTrue(savedReply(s).path("content").asText().startsWith(SelfHarmHelpTest.HELP_START), "the help is first on the record");
        assertTrue(pictureAsks.isEmpty(), "a turn that offers or starts a run asks for no picture at all: " + pictureAsks);
    }

    @Test void deletingTheConversationTakesHowThePictureAskEndedOffItsTurnLine(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Librarian.Session s = Librarian.Session.open(store);
        new Librarian(store, model(WORDS, p -> "{\"picture\": {\"kind\": \"portrait\", \"thing\": \"Orin Zatkin\"}}", new ArrayList<>()), Librarian.person(), s).say("Who is Orin Zatkin, and how does the pin-and-slot mechanism work?");
        JsonNode line = lastTurnLine(store);
        assertEquals("{\"ended\":\"taken\",\"kept\":\"\"}", line.path("picture").toString(), "no word of the person's, no answer of the model's: " + line);
        assertFalse(line.path("picture").toString().contains("Zatkin"));
        Librarian.Session.forgetWords(store, s.id, null);
        JsonNode forgotten = lastTurnLine(store);
        assertFalse(forgotten.has("picture") || forgotten.has("words"), "deleted: " + forgotten);
        assertEquals(s.id, forgotten.path("session").asText(), "the line itself stays, as before");
    }

    @Test void thePagesLiveViewShowsTheSavedReplyWhileThePictureIsAskedFor(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Librarian.Session s = Librarian.Session.open(store);
        Pages.Live live = new Pages.Live();
        live.add("A pin on one wheel");   // the model's words as they streamed
        Pages.LIVE.put(s.id, live);
        try {
            List<String> atTheAsk = new ArrayList<>();
            Researcher.Drive drive = model(WORDS, p -> { atTheAsk.add(live.text()); return "{\"picture\": null}"; }, new ArrayList<>());
            String reply = Pages.withLiveView(new Librarian(store, drive, Librarian.person(), s), s.id).say(ASK);
            assertEquals(List.of(reply), atTheAsk, "the whole reply, the library's line in it, in the live view while the picture was asked for");
            assertTrue(reply.contains(ADMISSION), reply);
            live.done = true;
            Researcher.Drive later = model("Another reply, about the dials.", p -> "{\"picture\": null}", new ArrayList<>());
            Pages.withLiveView(new Librarian(store, later, Librarian.person(), s), s.id).say(ASK);
            assertEquals(reply, live.text(), "a live view of a turn that is over is not written");
        } finally { Pages.LIVE.remove(s.id); }
    }
}
