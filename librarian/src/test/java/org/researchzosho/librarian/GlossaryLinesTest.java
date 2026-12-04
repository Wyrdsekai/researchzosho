package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A glossary entry is made from a line that says it is one, never from a request for work in the same shape (2026-12-02). A glossary entry
 * is a rule every later translation into its language follows; "write a summary of the war as a timeline in English" was read as one
 * ("a summary of the war" → "a timeline"), and so were requests for work in six other languages ("traduce el resumen como una lista en
 * inglés", "переводи отчёт как таблицу на английский"). An entry is now said with "always" or "from now on", the glossary named, or the
 * explicit "glossary: X → Y (language)" form, in English as in every other language (2026-12-03: "render the findings as bullet points in
 * German" and "translate the report as tables in English" still made one when only "a" or "an" after "as" told work from an entry). The
 * glossary's check runs before the translation ask, so "always translate X as Y in Z" is an entry; the bare "render X as Y in Z" and
 * "translate X as Y in Z" go on to the other turns and to the model, which has the glossary among its tools.
 */
class GlossaryLinesTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String MODEL = "the model's own answer";
    @TempDir Path tmp;
    LibraryStore store;
    Librarian.Session session;
    Librarian lib;

    @BeforeEach void chat() throws Exception {
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        session = Librarian.Session.open(store);
        lib = new Librarian(store, OwnTurnsClaimTest.answering(), Librarian.person(), session);
    }

    @AfterEach void back() { Chrome.clear(); }

    static Map<String, String> entry(String line) {
        return ChatWords.ask("glossary.add", line, TranslateTurn.places(), false, x -> !ChatWords.language(x.getOrDefault("lang", "")).isEmpty() && x.get("term") != null && x.get("rendering") != null);
    }

    @Test void aRequestForWorkInTheGlossarysShapeMakesNoEntryAndReachesTheModel() throws Exception {
        for (String line : List.of("write a summary of the war as a timeline in English", "put the main findings as a table in French", "render the findings as a table in German", "translate the summary as a list in English",
                "render the findings as bullet points in German", "translate the report as tables in English")) {
            assertNull(entry(line), line);
            assertEquals(MODEL, lib.say(line), line);
        }
        assertTrue(Glossary.list(store).isEmpty(), "no entry was made: " + Glossary.list(store));
    }

    @Test void anEntrySaidAsOneIsStillMadeAndListed() throws Exception {
        assertTrue(lib.say("in the glossary, write Acme Corp as Acme AG in German").startsWith("The glossary renders \"Acme Corp\" as \"Acme AG\" in German"));
        assertTrue(lib.say("write Gear train as Räderwerk in German in the glossary").startsWith("The glossary renders \"Gear train\" as \"Räderwerk\" in German"));
        assertTrue(lib.say("to the glossary, put Saros as サロス in Japanese").startsWith("The glossary renders \"Saros\" as \"サロス\" in Japanese"));
        assertTrue(lib.say("glossary: Antikythera → アンティキティラ (Japanese)").startsWith("The glossary renders \"Antikythera\" as \"アンティキティラ\" in Japanese"));
        assertTrue(lib.say("always render Acme Corp as アクメ社 in Japanese").startsWith("The glossary renders \"Acme Corp\" as \"アクメ社\" in Japanese"), "the chat's phrase every translation note gives");
        // the phrase notes gave before 2026-12-03, without "always": no entry; the line is the model's, which has the glossary among its tools
        assertEquals(MODEL, lib.say("render Saros as サロス in English"));
        assertTrue(Glossary.forLanguage(store, "en").isEmpty());
        assertEquals(Map.of("Saros", "サロス", "Antikythera", "アンティキティラ", "Acme Corp", "アクメ社"), Glossary.forLanguage(store, "ja"));
        assertEquals(Map.of("Acme Corp", "Acme AG", "Gear train", "Räderwerk"), Glossary.forLanguage(store, "de"));
        // the glossary is listed as before, and an entry made by mistake is removed by its term and its language
        String listed = lib.say("show me the glossary");
        assertTrue(listed.contains("Acme Corp → アクメ社 (Japanese)") && listed.contains("Gear train → Räderwerk (German)"), listed);
        assertTrue(lib.say("glossary").contains("Saros → サロス (Japanese)"));
        assertTrue(Glossary.remove(store, "Gear train", "de"));
        assertFalse(lib.say("show me the glossary").contains("Gear train"));
    }

    @Test void theGlossaryIsReadBeforeTheTranslationAsk() throws Exception {
        // "translate X as Y in Z from now on" is an entry, and reads as a translation ask too: the glossary's check comes first, and nothing is translated
        assertNotNull(TranslateTurn.parse("translate Saros as サロス in Japanese from now on"), "the same words read as a translation ask too: the order decides");
        assertTrue(lib.say("translate Saros as サロス in Japanese from now on").startsWith("The glossary renders \"Saros\" as \"サロス\" in Japanese"));
        assertNull(session.translateAsk());
        assertTrue(lib.say("always translate Antikythera as アンティキティラ in Japanese").startsWith("The glossary renders \"Antikythera\" as \"アンティキティラ\" in Japanese"));
        assertTrue(lib.say("from now on, translate Acme Corp as アクメ社 in Japanese").startsWith("The glossary renders \"Acme Corp\" as \"アクメ社\" in Japanese"));
        // without the words that make it an entry, the same line is no entry: it goes on to the translation ask, which has no file here
        // to act on, and to the model; nothing is kept for a file to come
        assertEquals(MODEL, lib.say("translate Saros as サロス in English"));
        assertEquals(MODEL, lib.say("translate the summary as a list in English"));
        assertNull(session.translateAsk());
        assertEquals(Map.of("Saros", "サロス", "Antikythera", "アンティキティラ", "Acme Corp", "アクメ社"), Glossary.forLanguage(store, "ja"));
        assertTrue(Glossary.forLanguage(store, "en").isEmpty());
    }

    @Test void inEveryLanguageFixedARequestForWorkMakesNoEntryAndAnEntrySaidAsOneDoes() {
        // the work lines, one a language, and the language's own way of saying an entry
        List<String[]> lines = List.of(
                new String[]{"render the findings as bullet points in German", "always render Acme Corp as Acme AG in German"},
                new String[]{"translate the report as tables in English", "from now on, translate Acme Corp as Acme Inc. in English"},
                new String[]{"render Acme Corp as Acme AG in German", "render Acme Corp as Acme AG in German from now on"},
                new String[]{"translate Acme Corp as Acme Inc. in English", "in the glossary, translate Acme Corp as Acme Inc. in English"},
                new String[]{"gib die Ergebnisse auf Deutsch als Tabelle wieder", "gib Acme Corp auf Deutsch immer als Acme AG wieder"},
                new String[]{"traduis le rapport par chapitres en anglais", "traduis toujours Acme Corp par Acmé en japonais"},
                new String[]{"traduce el resumen como una lista en inglés", "traduce siempre Acme Corp como Acme SA en inglés"},
                new String[]{"traduza o resumo como uma lista em inglês", "traduza sempre Acme Corp como Acme SA em inglês"},
                new String[]{"rendi il riassunto come una tabella in inglese", "rendi sempre Acme Corp come Acme SpA in inglese"},
                new String[]{"переводи отчёт как таблицу на английский", "всегда переводи Acme Corp как Акме на русский"},
                // a question about a word ("what is 龙 rendered as in English?") had the shape of an entry too, and made one: 龙 → 什么
                new String[]{"龙在英语里译成什么", "在英语里把 Acme Corp 一律译成 Acme 公司"},
                new String[]{"把报告在英语里译成表格", "以后在英语里把 Acme Corp 译成 Acme 公司"});
        for (String[] l : lines) {
            assertNull(entry(l[0]), "a request for work: " + l[0]);
            Map<String, String> e = entry(l[1]);
            assertNotNull(e, "an entry: " + l[1]);
            assertEquals("Acme Corp", e.get("term").strip(), l[1]);
        }
    }

    /** The phrase a translation's note gives for correcting a rendering, in each language, is one the chat reads as an entry. */
    @Test void theNotesPhraseInEveryLanguageMakesAnEntry() {
        String key = "A rendering is corrected with the glossary, whose rendering wins over this list: researchzosho glossary add \"<source>\" {0} \"<rendering>\", or \"always render <source> as <rendering> in {1}\" in the chat; then translate the document again. A second translation of the same document into the same language reuses the model's answers and checks them again against its own first pass.";
        Pattern quoted = Pattern.compile("[«“„「\"]\\s*([^«»“”„「」\"]+?)\\s*[»”“」\"]");
        List<String> faults = new ArrayList<>();
        for (String code : Chrome.available()) {
            Chrome c = Chrome.in(code);
            String said = c.t(key, "ja", c.languageName("ja"));
            String phrase = "";
            Matcher m = quoted.matcher(said);
            while (m.find()) if (m.group(1).length() > phrase.length() && !m.group(1).startsWith("researchzosho")) phrase = m.group(1);
            // as a person types it: without the narrow spaces French sets inside its quotation marks
            String line = phrase.replaceAll("^[\\s\\u00A0\\u202F]+|[\\s\\u00A0\\u202F]+$", "").replaceFirst("<[^>]+>", "Acme Corp").replaceFirst("<[^>]+>", "アクメ社");
            Map<String, String> e = entry(line);
            if (e == null || !e.get("term").strip().equals("Acme Corp") || !e.get("rendering").strip().equals("アクメ社") || !ChatWords.language(e.get("lang")).equals("ja")) faults.add(code + ": " + line + " → " + e);
        }
        assertTrue(faults.isEmpty(), "the note gives a phrase the chat does not read as an entry: " + faults);
    }
}
