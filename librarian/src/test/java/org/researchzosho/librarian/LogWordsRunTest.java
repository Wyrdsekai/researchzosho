package org.researchzosho.librarian;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the logs keep of a person's words in one library's own process: a run whose question, sub-question and report title hold a made-up
 * word and which reads a page whose address holds it, served by a stand-in for the web, on a model that costs money (so the spending ledger
 * has the run's line); a program subscribed to the library's changes, and a reader who then searches, asks and lists the reports. With
 * log_words none, the files under the library that hold the word are exactly the library's own records SECURITY.md names (a file that
 * comes to hold it fails this test), and none of the program's log lines or what it wrote to its error stream holds it; the spending
 * ledger and the webhooks' log name the report by its number. With keep, the logs keep what they kept before.
 */
class LogWordsRunTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String WORD = "Vellicombe";   // made up: in nothing but what this test sends
    static final String PAGE = "https://mill.example/" + WORD.toLowerCase(Locale.ROOT) + "-records";

    String home;
    HttpServer answering, hook;
    final AtomicInteger posts = new AtomicInteger();   // what the subscribed program was sent
    ListAppender<ILoggingEvent> lines;
    PrintStream errWas;
    ByteArrayOutputStream err;

    @BeforeEach void isolate(@TempDir Path tmp) {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        lines = new ListAppender<>(); lines.start(); root().addAppender(lines);
        errWas = System.err; err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(new OutputStream() {
            @Override public void write(int b) { err.write(b); errWas.write(b); }
            @Override public void write(byte[] b, int off, int len) { err.write(b, off, len); errWas.write(b, off, len); }
        }, true, StandardCharsets.UTF_8));
    }

    @AfterEach void restore() {
        System.setErr(errWas);
        root().detachAppender(lines); lines.stop();
        if (answering != null) answering.stop(0);
        if (hook != null) hook.stop(0);
        Config.provide(Map.of());
        System.setProperty("user.home", home); Config.invalidate();
    }

    static Logger root() { return ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME); }

    /** The scripted drive of the runner's own tests, reading the page of this test where it reads its own. */
    static final class MarkedDrive extends ResearcherTest.ScriptedDrive {
        { GivenAddresses.received("1. The mill's records — " + PAGE); }
        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            ObjectNode m = super.chat(history, tools, maxTokens, toolChoice);
            for (JsonNode c : m.path("tool_calls")) {
                ObjectNode f = (ObjectNode) c.path("function");
                f.put("arguments", f.path("arguments").asText().replace("https://example.org/gears", PAGE));
            }
            return m;
        }
        @Override public String classify(ArrayNode messages, int maxTokens) { return super.classify(messages, maxTokens).replace("https://example.org/gears", PAGE); }
    }

    record Run(LibraryStore store, String job, String report) { }

    Run run(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        Patrons.setDefault(store, Patrons.Level.write);
        answering = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        answering.createContext("/", ex -> { byte[] out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"no\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8); ex.sendResponseHeaders(200, out.length); ex.getResponseBody().write(out); ex.close(); });
        answering.start();
        String drive = "http://127.0.0.1:" + answering.getAddress().getPort();
        Config.set("RESEARCHZOSHO_DRIVE", drive); Config.set("RESEARCHZOSHO_MODEL", "placeholder-model");
        ModelEntries.put("cheap", drive, "cheap-model", "1/2/0.1", null, "5", "a test entry");   // a model that costs money: the run's line goes on the spending ledger
        hook = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);   // a reader's program that takes the library's changes
        hook.createContext("/", ex -> { ex.getRequestBody().readAllBytes(); posts.incrementAndGet(); ex.sendResponseHeaders(204, -1); ex.close(); });
        hook.start();
        LibraryProtocol p = new LibraryProtocol(store);
        p.subscribe(reader(M.createObjectNode().put("url", "http://127.0.0.1:" + hook.getAddress().getPort() + "/changes")));
        LibrarianDaemon daemon = LibrarianDaemon.start(store, "127.0.0.1", 0, drive, "placeholder-model", -1);
        // the runner as the service makes it, its lines on the research log; the model scripted, the web a stand-in
        daemon.researcherFactory = d -> { ResearcherTest.ScriptedDrive sd = new MarkedDrive(); sd.criticWantsMore = false; return new Researcher(sd, new ResearcherTest.FakeTools(), line -> Crews.log(store, "research", line, 0), 2); };
        try {
            ObjectNode ask = M.createObjectNode();
            ask.put("question", "When did the " + WORD + " mill on the upper river close? Its records are at " + PAGE);
            ask.putArray("sub_questions").add("What did the " + WORD + " mill grind?");
            ask.put("title", "The " + WORD + " mill");
            ask.put("model", "cheap");
            ask.putObject("patron").put("did", "did:key:mill-reader").put("name", "a reader").put("runtime", "a-test");
            String id = daemon.research(ask, Patrons.Patron.PERSON).path("job_id").asText();
            JsonNode j = daemon.jobs().get(id);
            long t0 = System.currentTimeMillis();
            while (!Set.of("done", "failed", "stopped").contains(j.path("state").asText()) && System.currentTimeMillis() - t0 < 60_000) { Thread.sleep(100); j = daemon.jobs().get(id); }
            assertEquals("done", j.path("state").asText(), j.toString());
            Matcher m = Pattern.compile("investigation (I-\\d{4}-[a-z0-9-]+)").matcher(j.path("result").asText());
            assertTrue(m.find(), "a report was filed: " + j);
            // what a reader then does with it
            p.search(reader(M.createObjectNode().put("query", WORD)));
            p.ask(reader(M.createObjectNode().put("question", "What did the " + WORD + " mill grind?")));
            p.reports(reader(M.createObjectNode().put("words", WORD)));
            long t1 = System.currentTimeMillis();
            while (!Files.exists(Webhooks.log(store)) && System.currentTimeMillis() - t1 < 30_000) Thread.sleep(100);   // the report's change, sent to the program
            assertTrue(posts.get() > 0 && Files.exists(Webhooks.log(store)), "the subscribed program was sent the report's change");
            return new Run(store, id, m.group(1));
        } finally { daemon.stop(); }
    }

    static ObjectNode reader(ObjectNode a) { a.putObject("patron").put("did", "did:key:mill-reader").put("name", "a reader").put("runtime", "a-test"); return a; }

    /**
     * The files that may hold a person's words with log_words none: the library's own records, as SECURITY.md names them ("What `none`
     * does not change"): the run's record, its trace, the list of runs, the reports, the catalogue (its index and what it holds), the
     * open questions, the change feed, the library's record of its searches, and the three working records that keep whole ids.
     */
    static boolean ownRecord(String f) {
        return f.startsWith("catalog/jobs/") || f.startsWith("catalog/traces/") || f.equals("catalog/runs.jsonl") || f.startsWith("investigations/")
                || f.startsWith(".index/") || f.startsWith("findings/") || f.startsWith("frontier/") || f.equals("catalog/changes.log")
                || f.equals("catalog/searches.jsonl") || f.equals("catalog/heat.log") || f.equals("catalog/report-standing.tsv") || f.equals("catalog/inventory.log");
    }

    /** Every file under {@code dir} whose text holds the word, by its path under it. */
    static List<String> holding(Path dir) throws Exception {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path f : s.filter(Files::isRegularFile).toList())
                if (new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT))) out.add(dir.relativize(f).toString().replace('\\', '/'));
        }
        return out;
    }

    List<String> said() {
        List<String> out = new ArrayList<>();
        for (ILoggingEvent e : lines.list) if (e.getFormattedMessage().toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT))) out.add(e.getFormattedMessage());
        String e = err.toString(StandardCharsets.UTF_8);
        if (e.toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT))) out.add("stderr: " + e);
        return out;
    }

    @Test
    void withNoneNoLogAndNoSpendingLineHoldsAWordOfTheAskTheTitleOrThePage(@TempDir Path tmp) throws Exception {
        Config.provide(Map.of(LogWords.SETTING, LogWords.NONE));
        Run r = run(tmp);
        assertTrue(r.report().toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT)), "the report's id carries its title's words: " + r.report());
        List<String> found = holding(r.store().root());
        assertTrue(found.contains("investigations/" + r.report() + ".md"), "the report keeps its title and the page: " + found);
        assertTrue(found.stream().anyMatch(f -> f.startsWith("catalog/jobs/")), "the run's record keeps the question: " + found);
        List<String> others = new ArrayList<>();
        for (String f : found) if (!ownRecord(f)) others.add(f);
        assertEquals(List.of(), others, "nothing but the library's own records, as SECURITY.md names them, holds the word: " + found);
        assertFalse(Files.readString(Webhooks.log(r.store())).toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT)), "the webhooks' log names the report by its number");
        assertTrue(Files.readString(Webhooks.log(r.store())).contains(" " + r.report().substring(0, 6) + "\t"), Files.readString(Webhooks.log(r.store())));
        assertEquals(List.of(), said(), "nor the program's log lines and its error stream");
        String spend = Files.readString(r.store().root().resolve("catalog").resolve("spend.jsonl"));
        assertTrue(spend.contains("\"report\":\"" + r.report().substring(0, 6) + "\""), "the report by its number: " + spend);
        String circulation = Files.readString(r.store().circulationFile());
        assertTrue(circulation.contains("research-job\t" + r.job() + " by patron:did:key:mill-reader\n"), circulation);
        String crews = Files.readString(r.store().root().resolve("catalog").resolve("crews.log"));
        assertTrue(crews.lines().filter(l -> l.contains("\tresearch\t")).count() >= 3, "the research log was written, without the words: " + crews);
    }

    @Test
    void withKeepTheLogsKeepWhatTheyKeptBefore(@TempDir Path tmp) throws Exception {
        Config.provide(Map.of(LogWords.SETTING, LogWords.KEEP));
        Run r = run(tmp);
        String circulation = Files.readString(r.store().circulationFile());
        assertTrue(circulation.contains("research-job\t" + r.job() + " by patron:did:key:mill-reader :: When did the " + WORD + " mill on the upper river close?"), circulation);
        String crews = Files.readString(r.store().root().resolve("catalog").resolve("crews.log"));
        assertTrue(crews.contains("worker \"What did the " + WORD + " mill grind?"), "the research log quotes the sub-question, as it did: " + crews);
        String spend = Files.readString(r.store().root().resolve("catalog").resolve("spend.jsonl"));
        assertTrue(spend.contains("\"report\":\"" + r.report() + "\""), spend);
        assertFalse(holding(r.store().root()).isEmpty());
    }
}
