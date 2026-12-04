package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The chat's own turns claim a line only when what they would act on is there, or the words point at it (2026-12-02). The owner asked the
 * chat for research and named a model for it, and the models' turn answered with the list of the model entries; probed afterwards, the
 * three other turns that answer with no model asked did the same with questions about the world: a question about how a book was
 * translated was answered "Which file?", "show me what the library has on tide mills in French" "Which report?", and "what is this?" with
 * no picture "Attach the picture". Such a line is now the model's, which has the library's tools and can ask what was meant; the real
 * asks beside them are the turns' as before. A stand-in model answers every line it is given, so a line the turns left to it says so.
 */
class OwnTurnsClaimTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String MODEL = "the model's own answer";
    @TempDir Path tmp;
    LibraryStore store;
    Librarian.Session session;
    Librarian lib;
    Supplier<List<Images.Engine>> engines;

    /** The chat's model: it answers every line in words. */
    static Researcher.Drive answering() {
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return M.createObjectNode().put("role", "assistant").put("content", MODEL); }
            @Override public String classify(ArrayNode messages, int maxTokens) { return ""; }
            @Override public int contextWindow() { return 16384; }
        };
    }

    @BeforeEach void chat() throws Exception {
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        session = Librarian.Session.open(store);
        lib = new Librarian(store, answering(), Librarian.person(), session);
        engines = Images.ENGINES;
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> List.of()));   // a picture search finds nothing, and asks no one
        Translation.ANY_MODEL = () -> true; Translation.DRIVE_ANSWERS = url -> true;
        TranslationScores.SCORERS = () -> new TranslationScores.Scorers(TranslationTest.labseStandIn(), null); Translation.SETUP_SAID = () -> "";
        TranslateTurn.DIRECTION_READER = (entry, system, message) -> "NONE";   // the words nothing else took: no model is asked about them here
    }

    @AfterEach void back() {
        Images.ENGINES = engines; Translation.ANY_MODEL = Translation::anyModelNow; Translation.DRIVE_ANSWERS = Crews::driveAnswers; Chrome.clear();
        TranslationScores.SCORERS = TranslationScores::configured; TranslateTurn.DIRECTION_READER = TranslateTurn::askTheChatModel;
        Translation.SETUP_SAID = () -> { String a = TranslationScores.labseSetupSaid(), b = TranslationScores.metricxSetupSaid(); return a.isEmpty() ? b : b.isEmpty() ? a : a + "; " + b; };
    }

    /** The line is the model's: no turn of the library's took it, and the model answered it. */
    void theModels(String line) throws Exception {
        assertEquals(MODEL, lib.say(line), line);
        assertNull(session.translateAsk(), "no ask kept for the next file: " + line);
    }

    // ---- the quick answer and the draft check (2026-12-03): the words that ask for one, and nothing that only looks like them ----

    @Test void aLineThatOnlyLooksLikeAQuickAnswerOrADraftCheckIsTheModels() throws Exception {
        for (String line : List.of(
                "check: is the ferry running today?",                       // no bare "check:" (the owner's word)
                "a quick question: when did the ferry stop?",
                "Quickly, when did the ferry stop running?",
                "can you check this draft for me later?",
                "Check the draft I sent yesterday",
                "クイックな質問です。フェリーはいつ止まりましたか",
                "Schnell eine Frage: wann fährt die Fähre?",
                "vérifie ce document : il est faux",
                "检查这份草稿：它错了",
                "быстрее бы ответ: когда паром?",
                "research this in depth",                                    // the button's words, with no quick answer before them
                "try again with more time",
                "これを詳しく調べる")) {
            assertNull(QuickTurn.parse(line), line);
            theModels(line);
        }
    }

    // ---- translate ----

    @Test void aQuestionAboutTheWorldInATranslationsWordsIsTheModels() throws Exception {
        for (String line : List.of(
                "find out how the Tale of Genji was first translated into English and who published it",
                "which of Tolstoy's novels were translated to Japanese in the 1920s? use the web",
                "looking for the best study of how the Bible was translated into German, and what Luther changed",
                "we want the history of manga being translated to English, the publishers, the dates and the numbers sold",
                "research how Luther translated the Bible into German",
                "translate my thesis into German")) {   // a document nothing on the shelves matches, no file here: changed on purpose, it was "Which file?"
            assertTrue(TranslateTurn.parse(line) != null || TranslateTurn.mentions(line), "the words are a translation's: " + line);
            assertNull(TranslateTurn.reply(store, session, Librarian.person(), line), line);
            theModels(line);
        }
        // in Japanese and in French: a question about a translation is the model's, an ask that points at a file is the turn's
        for (String line : List.of("源氏物語を最初に英語に翻訳したのは誰ですか", "traduire la Bible en allemand a pris combien d'années ?")) {
            assertNotNull(TranslateTurn.parse(line), "read as a translation ask: " + line);
            theModels(line);
        }
    }

    @Test void anAskThatPointsAtAFileIsTheTurnsWithOrWithoutTheFile() throws Exception {
        assertTrue(lib.say("translate this chapter into German").startsWith("Which file?"));
        assertNotNull(session.translateAsk(), "kept for the file that comes next");
        session.translateAsk(null);
        assertTrue(lib.say("translate saros notes.md into German").startsWith("Which file?"), "a file's name with its format points at a file");
        session.translateAsk(null);
        assertEquals(Chrome.in("ja").t(TranslateTurn.WHICH_FILE), withChrome("ja", () -> lib.say("このファイルを日本語に翻訳して")));
        session.translateAsk(null);
        assertEquals(Chrome.in("fr").t(TranslateTurn.WHICH_FILE), withChrome("fr", () -> lib.say("traduis ce fichier en japonais")));
        session.translateAsk(null);
        // with the file attached: the turn plans the run and asks the tier
        Path f = TranslateTurnTest.notes(Files.createDirectories(tmp.resolve("docs")), "chapter one.md");
        session.att = M.createObjectNode().put("name", "chapter one.md").put("path", f.toString());
        String planned = lib.say("translate this chapter into German");
        assertTrue(planned.contains("Into German as md") && planned.contains("Checked, quick, reviewed or thorough?"), planned);
        // a question about the world with a file attached is the turn's to ask about, as before: the file is there
        session.att = M.createObjectNode().put("name", "chapter one.md").put("path", f.toString());
        assertNotEquals(MODEL, lib.say("find out how the Tale of Genji was first translated into English"));
    }

    // ---- read-in ----

    @Test void aQuestionAboutTheWorldInAReadInsWordsIsTheModels() throws Exception {
        for (String line : List.of("show me what the library has on tide mills in French", "give me a short summary of the Meiji restoration in English", "read the latest news about the Mars mission in Spanish")) {
            assertNotNull(ReadInTurn.parse(line), "a read-in's words: " + line);
            assertFalse(ReadInTurn.pointsAtAReport(ReadInTurn.parse(line)), line);
            theModels(line);
        }
        for (String line : List.of("明治維新の要約を英語でお願い", "montre-moi ce que la bibliothèque a sur les moulins à marée en français")) {
            assertNotNull(ReadInTurn.parse(line), "read as a read-in: " + line);
            theModels(line);
        }
    }

    @Test void anAskThatPointsAtAReportIsTheTurns() throws Exception {
        String which = "Which report? Name it by its id, or open it in this conversation first, and say again which language to read it in.";
        assertEquals(which, lib.say("read this in Japanese"), "nothing shown yet: the turn asks which");
        assertEquals(Chrome.in("ja").t(ReadInTurn.UNRESOLVED), withChrome("ja", () -> lib.say("これを日本語で読んで")));
        assertEquals(Chrome.in("fr").t(ReadInTurn.UNRESOLVED), withChrome("fr", () -> lib.say("lis ce rapport en japonais")));
        assertTrue(ReadInTurn.pointsAtAReport(new ReadInTurn.Ask("", "ja")), "the words empty: \"read in Japanese\"");
        assertTrue(ReadInTurn.pointsAtAReport(new ReadInTurn.Ask("I-0012-saros", "ja")));
        assertTrue(ReadInTurn.pointsAtAReport(new ReadInTurn.Ask("the dossier on Ada Example", "de")));
        // after a report was shown: read in the language asked
        String id = "I-0001-why-eclipses-repeat";
        store.write(new Investigation(id, "Why do eclipses repeat?", Finding.State.accepted, "model:test", Instant.now().toString(), List.of(), List.of(), "## Answer\n\nThe saros, every 18 years [1].\n\n## References\n\n[1] https://example.org/saros\n", "en"));
        ObjectNode tool = M.createObjectNode(); tool.put("role", "tool"); tool.put("name", "library_get"); tool.put("content", "{\"id\":\"" + id + "\",\"title\":\"Why do eclipses repeat?\"}");
        session.append(tool);
        assertTrue(lib.say("read this in Japanese").startsWith("Translating \"Why do eclipses repeat?\" into Japanese now (J-"));
        // and a question about the world after it is still the model's
        theModels("show me what the library has on tide mills in French");
    }

    // ---- pictures ----

    @Test void whatIsThisWithNoPictureIsTheModels() throws Exception {
        for (String line : List.of("what is this?", "who is this?", "what does this show")) {
            assertTrue(ImagesTurn.describes(line), line);
            assertNull(ImagesTurn.reply(store, session, Librarian.person(), line), line);
            theModels(line);
        }
        for (String line : List.of("これは何ですか", "c'est quoi ça")) {
            assertTrue(ImagesTurn.describes(line), "read as a describe form: " + line);
            theModels(line);
        }
    }

    @Test void anAskThatNamesAPictureIsTheTurnsWithOrWithoutOne() throws Exception {
        String attach = "Attach the picture to the message and ask again.";
        assertTrue(lib.say("describe this picture").startsWith(attach));
        assertTrue(lib.say("what is in this photo?").startsWith(attach));
        assertTrue(withChrome("ja", () -> lib.say("この画像を説明して")).startsWith(Chrome.in("ja").t(ImagesTurn.ATTACH).substring(0, 8)));
        assertTrue(withChrome("fr", () -> lib.say("décris cette image")).startsWith(Chrome.in("fr").t(ImagesTurn.ATTACH).substring(0, 8)));
        // a picture attached: "what is this?" and "describe this picture" are the turn's (the seeing model is not set up here, and it says so)
        Path pic = tmp.resolve("pic.png");
        Files.write(pic, Vision.square(10, 20, 30));
        for (String line : List.of("what is this?", "describe this picture")) {
            session.att = M.createObjectNode().put("name", "pic.png").put("path", pic.toString());
            String said = lib.say(line);
            assertNotEquals(MODEL, said, line);
            assertFalse(said.startsWith(attach), line + ": " + said);
        }
        // a search for pictures is the turn's
        assertNotEquals(MODEL, lib.say("please find pictures of lighthouses"));
        // the words for a picture, in their forms, by every language's own words
        for (String named : List.of("describe this picture", "what is in this photo?", "beschreibe dieses Bild", "опиши эту картинку", "descrivi questa immagine", "describe esta imagen", "descreva esta imagem", "描述这张图片", "이 사진을 설명해 줘", "この写真を説明して"))
            assertTrue(ImagesTurn.namesAPicture(named), named);
        for (String bare : List.of("what is this?", "who is this?", "was ist das", "что это", "cos'è questo", "qué es esto", "o que é isto", "这是什么", "이게 뭐예요", "これは何"))
            assertFalse(ImagesTurn.namesAPicture(bare), bare);
    }

    @Test void moreLikeThisWithNoPictureIsTheModels() throws Exception {
        String attach = "Attach the picture to the message and ask again.";
        // with no picture attached and none found in this conversation, a likeness that names no picture is about what the conversation shows
        for (String line : List.of("show me more like this", "find places like this", "find buildings like this")) {
            assertTrue(ImagesTurn.same(line) != null || ChatWords.ask("pictures.like", line, ImagesTurn.places()) != null, "a likeness: " + line);
            assertNull(ImagesTurn.reply(store, session, Librarian.person(), line), line);
            theModels(line);
        }
        assertNotNull(ChatWords.ask("pictures.like", "trouve des lieux comme ça", ImagesTurn.places()), "a likeness in French");
        theModels("trouve des lieux comme ça");
        // one that names a picture keeps the sentence, in every language whose forms name it (Japanese always does: この写真と…)
        assertTrue(lib.say("find more pictures of this person").startsWith(attach));
        assertTrue(lib.say("find pictures like this").startsWith(attach));
        assertTrue(withChrome("ja", () -> lib.say("この写真と似た場所を探して")).startsWith(Chrome.in("ja").t(ImagesTurn.ATTACH).substring(0, 8)));
        // pictures found earlier in this conversation: the turn's, as before
        session.imagesFound(List.of(new Images.Found("https://example.org/a.jpg", "https://example.org/a", "A", "Brave", 800, 600, "", "2026-12-02", "")));
        assertNotEquals(MODEL, lib.say("show me more like this"));
        // a picture attached: the turn's
        session.imagesFound(List.of());
        Path pic = tmp.resolve("like.png");
        Files.write(pic, Vision.square(10, 20, 30));
        session.att = M.createObjectNode().put("name", "like.png").put("path", pic.toString());
        String said = lib.say("find places like this");
        assertNotEquals(MODEL, said);
        assertFalse(said.startsWith(attach), said);
    }

    interface Said { String get() throws Exception; }

    static String withChrome(String code, Said said) throws Exception {
        Chrome.here(code);
        try { return said.get(); } finally { Chrome.clear(); }
    }
}
