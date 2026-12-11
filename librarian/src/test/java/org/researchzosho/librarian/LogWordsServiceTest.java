package org.researchzosho.librarian;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the logs keep of a person's words under an account service (a real library process): a run whose question, sub-question, title
 * and page address hold a made-up word, and that page added. The address is a stand-in's on this machine, which a library under a service
 * never reads (it refuses the add), and the run, which the stand-in model answers without a source, files no report (a report's title and
 * a page a run read are LogWordsRunTest's, in one library's own process). With log_words unset, which is none under a service, the
 * word is in no log file (the circulation log, the research log, the library process's log, any other), in none of the service's and the
 * node's log lines, in no audit entry and no spending record (the account store read whole, and the library's spending ledger); it is in
 * the run's own record, which is the person's library. With keep, the circulation log keeps the question as it did.
 */
class LogWordsServiceTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String WORD = "Zorblefaxen";   // made up: in nothing but what this test sends
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    StandInModel model; HttpServer page; AccountStore store; AccountService svc;
    ListAppender<ILoggingEvent> lines;

    @AfterEach void stop() throws Exception {
        try { if (svc != null) svc.stop(); if (store != null) store.close(); if (model != null) model.close(); if (page != null) page.stop(0); }
        finally {
            if (lines != null) { root().detachAppender(lines); lines.stop(); }
            for (String k : List.of("RESEARCHZOSHO_DRIVE", "RESEARCHZOSHO_MODEL", ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), Scheduler.NIGHTS, LogWords.SETTING)) Config.set(k, "");
            Config.set(RateLimits.Limit.API.setting(), "");
        }
    }

    static Logger root() { return ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME); }

    HttpResponse<String> post(String key, String path, String body) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Authorization", "Bearer " + key).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static void until(String what, long ms, BooleanSupplier is) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!is.getAsBoolean()) { assertTrue(System.currentTimeMillis() < end, "within " + ms + " ms: " + what); Thread.sleep(250); }
    }

    record Ran(String key, String job, Path accounts, Path folder, String address) { }

    Ran start(Path tmp, String setting) throws Exception {
        lines = new ListAppender<>();
        lines.start();
        root().addAppender(lines);   // the service's and the node's own log lines, as they are written in this process
        model = new StandInModel();
        page = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        page.createContext("/", x -> { x.getRequestBody().readAllBytes(); byte[] b = ("<html><title>The " + WORD + " mill</title><body>The " + WORD + " mill ground corn until 1911.</body></html>").getBytes(StandardCharsets.UTF_8); x.getResponseHeaders().set("Content-Type", "text/html"); x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); x.close(); });
        page.start();
        Config.set("RESEARCHZOSHO_DRIVE", model.url()); Config.set("RESEARCHZOSHO_MODEL", "stand-in"); Config.set(Scheduler.NIGHTS, "off");
        Config.set(ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), "1/2/0.5");
        Config.set(RateLimits.Limit.API.setting(), "off");
        if (setting != null) Config.set(LogWords.SETTING, setting);
        Path accounts = tmp.resolve("accounts");
        store = AccountStore.open(accounts.resolve("accounts.db").toString());
        store.setCap("*", Caps.JOBS_AT_ONCE, -1);
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new ChildLibraries(store, self));
        AccountService.Made ann = AccountService.newAccount(store, accounts, "Ann Example", "", false, "the test");
        String key = store.mintKey(ann.account().id(), ann.library().id(), "write", "the test").secret();
        String address = "http://127.0.0.1:" + page.getAddress().getPort() + "/" + WORD.toLowerCase(Locale.ROOT) + "-mill.html";
        post(key, "/v1/add", M.writeValueAsString(M.createObjectNode().put("url", address)));   // the page, added: a library under a service reaches no address of this machine, so its gate refuses it
        JsonNode filed = M.readTree(post(key, "/v1/research", M.writeValueAsString(M.createObjectNode()
                .put("question", "When did the " + WORD + " mill on the upper river close? Its page is " + address)
                .put("title", "The " + WORD + " mill")
                .set("sub_questions", M.createArrayNode().add("What did the " + WORD + " mill grind?")))).body());
        String job = filed.path("job_id").asText();
        assertTrue(job.startsWith("J-"), filed.toString());
        return new Ran(key, job, accounts, Path.of(store.library(ann.library().id()).folder()), address);
    }

    String state(Ran r) { try { return M.readTree(post(r.key(), "/v1/job", "{\"job_id\":\"" + r.job() + "\"}").body()).path("job").path("state").asText(); } catch (Exception e) { return ""; } }

    /** Every file under {@code dir} whose text holds the word, by its path under {@code dir}. */
    static List<String> holding(Path dir) throws Exception {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                String text = new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
                if (text.contains(WORD.toLowerCase(Locale.ROOT))) out.add(dir.relativize(f).toString().replace('\\', '/'));
            }
        }
        return out;
    }

    @Test
    void unsetUnderAServiceNoLogNoAuditEntryAndNoSpendingRecordHoldsAWordOfTheAsk(@TempDir Path tmp) throws Exception {
        Ran r = start(tmp, null);
        until("the run ended", 300_000, () -> Set.of("done", "failed").contains(state(r)));
        assertEquals("done", state(r));
        svc.stop(); svc = null;   // every process has written what it writes
        Path library = r.folder().resolve(LibraryPlaces.LIBRARY);
        List<String> found = holding(r.accounts());
        // the person's library holds the words: the run's record, its trace, the questions it left open
        assertTrue(found.stream().anyMatch(f -> f.contains("/catalog/jobs/")), "the run's record keeps the question: " + found);
        // the logs, the store and the ledger read whole
        List<String> logs = new ArrayList<>();
        for (String f : found) if (f.endsWith(".log") || f.contains("accounts.db") || f.endsWith("spend.jsonl")) logs.add(f);
        assertEquals(List.of(), logs, "no log file, no audit entry, no use and no spending record holds the word");
        assertTrue(Files.exists(library.resolve("catalog").resolve("circulation.log")) && Files.exists(library.resolve("catalog").resolve("crews.log"))
                && Files.exists(LibraryPlaces.log(r.folder())) && Files.exists(library.resolve("catalog").resolve("spend.jsonl")), "each was written");
        String circulation = Files.readString(library.resolve("catalog").resolve("circulation.log"));
        assertTrue(circulation.contains("research-job\t" + r.job() + " by "), "the run and who asked: " + circulation);
        List<String> said = new ArrayList<>();
        for (ILoggingEvent e : lines.list) if (e.getFormattedMessage().toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT))) said.add(e.getFormattedMessage());
        assertEquals(List.of(), said, "none of the service's and the node's log lines");
        LoggerFactory.getLogger(AccountService.class).info("a line of the service's own, written after the run");
        assertTrue(lines.list.stream().anyMatch(e -> e.getFormattedMessage().equals("a line of the service's own, written after the run")), "the service's lines are the ones read");
        for (AccountStore.Audit a : store.audits(null, 0, 10_000)) assertTrue(!a.toString().toLowerCase(Locale.ROOT).contains(WORD.toLowerCase(Locale.ROOT)), a.toString());
    }

    @Test
    void withKeepTheCirculationLogKeepsTheQuestionAsItDid(@TempDir Path tmp) throws Exception {
        Ran r = start(tmp, LogWords.KEEP);
        Path circulation = r.folder().resolve(LibraryPlaces.LIBRARY).resolve("catalog").resolve("circulation.log");
        until("the ask was written down", 60_000, () -> { try { return Files.readString(circulation).contains("research-job"); } catch (Exception e) { return false; } });
        String log = Files.readString(circulation);
        assertTrue(log.contains("research-job\t" + r.job() + " by ") && log.contains(" :: When did the " + WORD + " mill on the upper river close?"), log);
    }
}
