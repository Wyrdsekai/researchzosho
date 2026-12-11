package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the operator's logs keep of a person's words (the setting log_words): as they always did with keep, and unset for a library of its
 * own; only the job's or the report's number and who asked with none, and unset under an account service. The library's own records
 * (the job, here) keep the words either way.
 */
class LogWordsTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String WORD = "Quillberant";   // a made-up word, in nothing but what these tests write
    static final String PROGRAM = "\"patron\":{\"did\":\"did:key:prog-1\",\"name\":\"a program\",\"runtime\":\"a-queue\"}";

    @TempDir Path tmp;
    LibraryStore store;

    @BeforeEach void open() throws Exception { store = new LibraryStore(tmp.resolve("lib")); store.init(); }
    @AfterEach void restore() { Config.provide(Map.of()); Hosted.end(store); ContentJudge.use(null); }

    String circulation() throws Exception { return Files.exists(store.circulationFile()) ? Files.readString(store.circulationFile()) : ""; }
    String crews() throws Exception { Path f = store.root().resolve("catalog").resolve("crews.log"); return Files.exists(f) ? Files.readString(f) : ""; }
    static String after(String line) { return line.substring(line.indexOf('\t') + 1); }   // the line without its time
    static List<String> lines(String log) { return log.lines().map(LogWordsTest::after).toList(); }

    void writeEach() throws Exception {
        store.circulate("research-job", "J-0012 by patron:did:key:prog-1", "When did the " + WORD + " mill close?");
        store.circulate("declined", "Why did the " + WORD + " mill close?");
        store.circulate("report-held", "I-0040-the-" + WORD.toLowerCase() + "-mill :: the claims wait for the keeper");
        store.circulate("quick-answer", "did:key:free (callers with no account)", null);
        Crews.log(store, "research J-0012", "worker \"what did the " + WORD + " mill grind?\": 3 turn(s)", 0);
        Crews.log(store, "settle J-0012", "I-0040-the-" + WORD.toLowerCase() + "-mill: 2 claim(s) accepted", 12);
    }

    /**
     * The setting's own words say what unset does in an encrypted library of one's own: the program's log, a plain file, keeps no words
     * (LibraryKeysTest.theProgramsOwnLogKeepsNoWordsWhileAnyEncryptedRootIsOpen shows that it does so), and not "keep" alone.
     */
    @Test
    void theSettingsWordsSayWhatUnsetDoesInAnEncryptedLibraryOfOnesOwn() {
        String said = Settings.named("log_words").what();
        assertTrue(said.contains("Unset: keep for a library of its own, but none in the program's log while the library is encrypted;"), said);
        assertFalse(said.contains("Unset: keep for a library of its own, none for"), "unset is not keep everywhere in a library of one's own: " + said);
    }

    @Test
    void aLibraryOfItsOwnKeepsTodaysLinesUnsetAndWithKeep() throws Exception {
        for (String setting : List.of("", LogWords.KEEP)) {
            Config.provide(setting.isEmpty() ? Map.of() : Map.of(LogWords.SETTING, setting));
            Files.deleteIfExists(store.circulationFile());
            Files.deleteIfExists(store.root().resolve("catalog").resolve("crews.log"));
            writeEach();
            assertEquals(List.of(
                    "research-job\tJ-0012 by patron:did:key:prog-1 :: When did the " + WORD + " mill close?",
                    "declined\tWhy did the " + WORD + " mill close?",
                    "report-held\tI-0040-the-quillberant-mill :: the claims wait for the keeper",
                    "quick-answer\tdid:key:free (callers with no account)"), lines(circulation()), "as the lines always were (" + setting + ")");
            assertEquals(List.of(
                    "research J-0012\t0ms\tworker \"what did the " + WORD + " mill grind?\": 3 turn(s)",
                    "settle J-0012\t12ms\tI-0040-the-quillberant-mill: 2 claim(s) accepted"), lines(crews()));
        }
    }

    @Test
    void noneKeepsTheNumberAndWhoAskedAndNothingOfWhatWasAsked() throws Exception {
        Config.provide(Map.of(LogWords.SETTING, LogWords.NONE));
        writeEach();
        assertEquals(List.of(
                "research-job\tJ-0012 by patron:did:key:prog-1",
                "declined\t",
                "report-held\tI-0040",
                "quick-answer\tdid:key:free (callers with no account)"), lines(circulation()));
        assertEquals(List.of("research J-0012\t0ms\t", "settle J-0012\t12ms\tI-0040"), lines(crews()));
        String all = circulation() + crews();
        assertFalse(all.toLowerCase().contains(WORD.toLowerCase()), all);
    }

    @Test
    void underAnAccountServiceUnsetIsNoneAndWhoeverRunsItMaySetKeep() throws Exception {
        Hosted.begin(store);
        assertFalse(LogWords.kept(store));
        writeEach();
        assertFalse(circulation().toLowerCase().contains(WORD.toLowerCase()), circulation());
        assertFalse(crews().toLowerCase().contains(WORD.toLowerCase()), crews());
        Config.provide(Map.of(LogWords.SETTING, LogWords.KEEP));
        assertTrue(LogWords.kept(store));
        store.circulate("desk", "did:key:zA", "What did the " + WORD + " mill grind?");
        assertTrue(circulation().endsWith("desk\tdid:key:zA :: What did the " + WORD + " mill grind?\n"), circulation());
        Hosted.end(store);
        Config.provide(Map.of());
        assertTrue(LogWords.kept(store), "a library of its own, unset");
        assertFalse(LogWords.kept(true), "the service's own processes, unset");
        assertEquals("https://mill.example/" + WORD, LogWords.address("https://mill.example/" + WORD), "a page's address, kept");
        Config.provide(Map.of(LogWords.SETTING, LogWords.NONE));
        assertEquals("(an address)", LogWords.address("https://mill.example/" + WORD));
    }

    @Test
    void aMarkIsTheJobsOrTheReportsNumberAndNothingAfterIt() {
        assertEquals("J-0012", LogWords.mark("J-0012 by patron:x :: a question"));
        assertEquals("I-0040", LogWords.mark("I-0040-the-" + WORD.toLowerCase() + "-mill: 2 claim(s)"));
        assertEquals("F-0007", LogWords.mark("F-0007"));
        assertEquals("", LogWords.mark("I-95 runs past the " + WORD + " mill"), "a number of fewer than four digits is a question's words");
        assertEquals("", LogWords.mark("Is J-00123x a code?"));
        assertEquals("", LogWords.mark(null));
    }

    @Test
    void theSpendingLedgerKeepsAReportsNumberWithoutItsTitlesWordsWithNone() throws Exception {
        ModelEntries.Entry e = new ModelEntries.Entry(ModelEntries.DEFAULT, "http://127.0.0.1:1", "stand-in", null, "", 0, "");
        Spend.record(store, "J-0012", "I-0040-the-" + WORD.toLowerCase() + "-mill", e, new long[]{10, 0, 5}, 0);
        Config.provide(Map.of(LogWords.SETTING, LogWords.NONE));
        Spend.record(store, "J-0013", "I-0041-the-" + WORD.toLowerCase() + "-weir", e, new long[]{10, 0, 5}, 0);
        List<String> reports = Spend.lines(store).stream().map(o -> o.path("report").asText()).toList();
        assertEquals(List.of("I-0040-the-quillberant-mill", "I-0041"), reports);
    }

    @Test
    void aResearchAsksLineKeepsTheRunAndWhoAskedWithNoneAndTheJobKeepsTheQuestion() throws Exception {
        ContentJudge.use(new ContentJudge(null, m -> "no"));
        LibraryProtocol p = new LibraryProtocol(store);
        String q = "When did the " + WORD + " mill on the upper river close?";
        String kept = p.research(M.readTree("{\"question\":\"" + q + "\"," + PROGRAM + "}"), LibraryProtocol.Way.PROGRAM).path("job_id").asText();
        Config.provide(Map.of(LogWords.SETTING, LogWords.NONE));
        String none = p.research(M.readTree("{\"question\":\"" + q.replace("upper", "lower") + "\"," + PROGRAM + "}"), LibraryProtocol.Way.PROGRAM).path("job_id").asText();
        assertEquals(List.of("research-job\t" + kept + " by patron:did:key:prog-1 :: " + q, "research-job\t" + none + " by patron:did:key:prog-1"), lines(circulation()));
        Jobs ledger = new Jobs(store, j -> { throw new IllegalStateException("filed only"); });
        assertEquals(q.replace("upper", "lower"), ledger.get(none).path("args").path("question").asText(), "the run's own record is the person's library: it keeps the question");
    }
}
