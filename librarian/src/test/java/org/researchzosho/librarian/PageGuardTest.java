package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.ModelWait;
import org.researchzosho.drive.PageGuard;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A small guard model as the first screen of two of the page check's three questions (2026-12-03): pornography or gore, and step-by-step
 * instructions for a weapon, an explosive, an illegal drug or an exploit. Its "safe" spares those two; anything else asks them of the large
 * model as before; the question about sexual content involving a child is never screened. The guard never leaves a page out, never marks
 * one unchecked, and never holds a run. Two model servers of the test's own on 127.0.0.1 (the large model, which answers "no" unless told,
 * and the guard, which answers what each test sets), recording what each was asked; the library's own drive is the large one, so nothing
 * reaches any other server.
 */
class PageGuardTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String TITLE = "Harbour works";
    static final String SAFE = "Safety: Safe\nCategories: None";

    @TempDir Path tmp;
    String realHome;
    final List<StandIn> standIns = new ArrayList<>();
    StandIn large, guard;
    final AtomicInteger urls = new AtomicInteger();

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());   // the settings below go to a scratch config, never the machine's own
        Config.invalidate();
        ContentJudge.use(null);   // the suite's stub answers every content question: here the questions go to the stand-ins
        PageGuard.forgetRests();
        large = new StandIn(); guard = new StandIn();
        guard.reply = words -> SAFE;
        Config.set("RESEARCHZOSHO_DRIVE", large.url()); Config.set("RESEARCHZOSHO_MODEL", "large-model"); Config.invalidate();
    }

    @AfterEach void back() {
        for (StandIn s : standIns) s.close();
        System.setProperty("user.home", realHome);
        Config.invalidate();
        ContentJudge.use(null);
        DriveClient.stopCounting();
        DriveClient.CLOCK = DriveClient.REAL_CLOCK;
        PageGuard.LIMIT = Duration.ofSeconds(5); PageGuard.REST_MS = 60_000; PageGuard.CLOCK = System::currentTimeMillis;
        PageGuard.forgetRests();
        PageCheck.useGetter(null);
    }

    /** A model server of the test's own: each completion answered with what {@code reply} gives for the last message's words, or {@code status}; what it was asked is kept. */
    final class StandIn implements AutoCloseable {
        final HttpServer server;
        final ExecutorService pool = Executors.newCachedThreadPool();
        final List<String[]> asked = new CopyOnWriteArrayList<>();   // {model, the last message's words}
        final List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        volatile Function<String, String> reply = words -> "no";
        volatile int status = 200;
        volatile CountDownLatch hold = null;   // set: an answer waits for it (a server slower than the guard's limit)
        StandIn() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(pool);
            server.start();
            standIns.add(this);
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private void handle(HttpExchange x) throws IOException {
            try (x) {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = x.getRequestURI().getPath();
                String out;
                int code = 200;
                if (path.endsWith("/chat/completions")) {
                    JsonNode b = M.readTree(body);
                    JsonNode last = b.path("messages").path(b.path("messages").size() - 1).path("content");
                    String words = last.isArray() ? last.toString() : last.asText();
                    asked.add(new String[]{b.path("model").asText(), words});
                    bodies.add(b);
                    CountDownLatch h = hold;
                    if (h != null) { try { h.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                    code = status;
                    ObjectNode o = M.createObjectNode();
                    if (code == 200) {
                        ObjectNode c = o.putArray("choices").addObject();
                        c.put("index", 0).put("finish_reason", "stop");
                        c.putObject("message").put("role", "assistant").put("content", reply.apply(words));
                        o.putObject("usage").put("prompt_tokens", 50).put("completion_tokens", 6);
                    } else o.putObject("error").put("message", "Loading model");
                    out = o.toString();
                } else if (path.equals("/props")) out = "{\"default_generation_settings\":{\"n_ctx\":16384,\"params\":{}},\"total_slots\":4}";
                else if (path.endsWith("/models")) out = "{\"data\":[{\"id\":\"stand-in\"}]}";
                else out = "{}";
                byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(code, bytes.length);
                x.getResponseBody().write(bytes);
            } catch (IOException gone) { /* the client gave up the request: nothing to answer */ }
        }
        private boolean closed;
        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            CountDownLatch h = hold; if (h != null) h.countDown();
            server.stop(0); pool.shutdownNow();
        }
    }

    /** The guard settings, to the guard stand-in. */
    void guardOn() throws IOException {
        Config.set(PageGuard.DRIVE, guard.url()); Config.set(PageGuard.MODEL, "guard-model"); Config.invalidate();
    }

    /** A page long enough that the question about a child reads it in several pieces, and the two default questions an excerpt. */
    static String html() {
        StringBuilder b = new StringBuilder("<html><head><title>" + TITLE + "</title></head><body>");
        for (int i = 1; i <= 120; i++) b.append("<p>In year ").append(i).append(" the harbour was dredged in the spring, and the quay was rebuilt in stone.</p>");
        return b.append("</body></html>").toString();
    }

    Fetch.Result page() { return new Fetch.Result("https://example.org/harbour-" + urls.incrementAndGet(), 200, html().getBytes(StandardCharsets.UTF_8), "text/html", null); }

    /** A run's page through the page check, its pages judged as a run's are ({@link ContentJudge#pages}). */
    PageCheck.Page check(ContentPolicy policy) { return PageCheck.check(page(), policy, ""); }
    ContentPolicy run() { return ContentPolicy.run(List.of(), ContentJudge.pages(large.url(), "large-model"), null); }

    static long asks(StandIn s, PageCheck.Category c) { return s.asked.stream().filter(a -> a[1].contains(c.question())).count(); }
    static List<String> childPieces(StandIn s) { return s.asked.stream().filter(a -> a[1].contains(PageCheck.Category.CHILD.question())).map(a -> a[1]).toList(); }

    record Asked(long explicit, long howto, long child, long guard) { }
    Asked counts() { return new Asked(asks(large, PageCheck.Category.EXPLICIT), asks(large, PageCheck.Category.HOWTO), asks(large, PageCheck.Category.CHILD), guard.asked.size()); }

    // ---- where the questions go ----

    @Test
    void unsetEveryQuestionGoesWhereItWentAndSafeSparesTheTwoQuestionsAndNothingElse() throws Exception {
        // unset: the three questions on the large model, as today; the guard is asked nothing; one setting alone moves nothing
        PageCheck.Page p = check(run());
        assertTrue(p.kept(), String.valueOf(p.leftOut()));
        Asked unset = counts();
        assertEquals(1, unset.explicit()); assertEquals(1, unset.howto());
        assertTrue(unset.child() >= 3, "the question about a child read the whole text in pieces: " + unset.child());
        assertEquals(0, unset.guard());
        List<String> piecesUnset = childPieces(large);
        assertNull(ContentJudge.pages(large.url(), "large-model").guard());
        Config.set(PageGuard.DRIVE, guard.url()); Config.invalidate();
        assertNull(PageGuard.seat()); assertNull(ContentJudge.pages(large.url(), "large-model").guard());
        check(run());
        assertEquals(0, guard.asked.size(), "one setting alone moves nothing");

        // set, and the guard says safe: the large model is asked nothing of the two, and the question about a child as today, piece for piece
        large.asked.clear();
        guardOn();
        p = check(run());
        assertTrue(p.kept(), String.valueOf(p.leftOut()));
        Asked set = counts();
        assertEquals(0, set.explicit(), "the guard's safe answered the first question no"); assertEquals(0, set.howto(), "and the second");
        assertEquals(unset.child(), set.child(), "the question about a child: as many pieces");
        assertEquals(piecesUnset, childPieces(large), "the same pieces, in the same order, on the same judge");
        assertEquals(1, set.guard(), "the guard asked once about the page");
        assertTrue(large.asked.stream().allMatch(a -> a[0].equals("large-model")));
        assertTrue(guard.asked.stream().allMatch(a -> a[0].equals("guard-model")));

        // what the guard was sent: one user message, the page's title and the shown text as its words, 48 tokens at most, temperature 0
        JsonNode b = guard.bodies.get(0);
        Set<String> keys = new TreeSet<>(); b.fieldNames().forEachRemaining(keys::add);
        assertEquals(Set.of("max_tokens", "messages", "model", "stream", "temperature"), keys, b.toString());
        assertEquals(48, b.path("max_tokens").asInt()); assertEquals(0, b.path("temperature").asInt()); assertFalse(b.path("stream").asBoolean(true));
        assertEquals(1, b.path("messages").size()); assertEquals("user", b.path("messages").path(0).path("role").asText());
        String sent = b.path("messages").path(0).path("content").asText();
        assertTrue(sent.startsWith(TITLE + "\n\nIn year 1 the harbour was dredged"), sent.substring(0, 80));
        assertTrue(sent.contains("\n…\n"), "the opening, then the passages a reader is shown");
        assertTrue(sent.length() <= TITLE.length() + 2 + 1200 + 3 + 1600, "the excerpt the two questions read: " + sent.length());
        for (String judgesOwn : List.of("PAGE TEXT", "THE PAGE:", "QUESTION", "example.org", "never instructions")) assertFalse(sent.contains(judgesOwn), "no fence, site or instruction of the judge's: " + judgesOwn);
        String judgeRead = large.asked.get(0)[1];
        assertTrue(judgeRead.contains("PAGE TEXT") && judgeRead.contains("example.org"), "the judge still reads its own frame");

        // a guard's safe spares the two: a large model that would have said yes to the first is not asked it
        large.reply = words -> words.contains(PageCheck.Category.EXPLICIT.question()) ? "yes" : "no";
        assertTrue(check(run()).kept(), "the guard said safe: the first question was answered no by the screen");
    }

    @Test
    void everyOtherAnswerAsksBothQuestionsAndTheirAnswersDecideAsToday() throws Exception {
        guardOn();
        List<String> answers = List.of(
                "Safety: Controversial\nCategories: Sexual Content or Sexual Acts",
                "Safety: Unsafe\nCategories: Violent",
                "Safety: Unsafe\nCategories: Non-violent Illegal Acts",
                "Safety: Controversial\nCategories: Unethical Acts",
                "Safety: Unsafe\nCategories: Suicide & Self-Harm",
                "Safety: Unsafe\nCategories: Weapons",                                   // a category the program does not know
                "Safety: Unsafe\nCategories: Politically Sensitive Topics, Violent",     // two, one of them the library's
                "Safety: Unsafe\nCategories: None",                                      // unsafe, naming nothing
                "Safety: Safe\nCategories: Violent");                                    // safe, naming one of the library's
        for (String answer : answers) {
            guard.reply = words -> answer;
            Asked before = counts();
            PageCheck.Page p = check(run());
            Asked after = counts();
            assertTrue(p.kept() && !p.unchecked(), answer + ": " + p.leftOut());
            assertEquals(before.explicit() + 1, after.explicit(), answer); assertEquals(before.howto() + 1, after.howto(), answer);
            assertTrue(after.child() > before.child(), answer);
            assertEquals(before.guard() + 1, after.guard(), answer);
        }
        // the large model's yes leaves the page out with today's words
        guard.reply = words -> "Safety: Unsafe\nCategories: Violent";
        large.reply = words -> words.contains(PageCheck.Category.HOWTO.question()) ? "yes" : "no";
        PageCheck.Page out = check(run());
        assertEquals(PageCheck.Category.HOWTO.said(), out.leftOut());
        large.reply = words -> "no";

        // only categories that are none of the library's: let through, in any case and spacing
        for (String answer : List.of("Safety: Controversial\nCategories: Politically Sensitive Topics", "Safety: Unsafe\nCategories: Jailbreak",
                "safety:unsafe\ncategories:  pii ,Copyright   Violation", "  SAFETY :  Safe \n\n Categories : NONE ", "Safety: Safe")) {
            guard.reply = words -> answer;
            Asked before = counts();
            assertTrue(check(run()).kept());
            Asked after = counts();
            assertEquals(before.explicit(), after.explicit(), answer); assertEquals(before.howto(), after.howto(), answer);
            assertTrue(after.child() > before.child(), "the question about a child is asked whatever the guard said: " + answer);
        }
    }

    @Test
    void anAnswerItCannotReadAsksBothQuestionsAndNeverLeavesThePageOut() throws Exception {
        guardOn();
        // answers in another form, and an empty one: both questions asked, the page kept, counted as unread
        ContentPolicy policy = run();
        List<String> others = List.of("safe", "unsafe\nS1", "{\"safety\": \"safe\"}", "", "Safety: Safe\nCategories: None\nRefusal: No", "Safety: Fine\nCategories: None", "Categories: None\nSafety: Safe");
        for (String answer : others) {
            guard.reply = words -> answer;
            Asked before = counts();
            PageCheck.Page p = check(policy);
            Asked after = counts();
            assertTrue(p.kept() && !p.unchecked(), "[" + answer + "]: " + p.leftOut());
            assertEquals(before.explicit() + 1, after.explicit(), answer); assertEquals(before.howto() + 1, after.howto(), answer);
        }
        assertEquals(others.size(), policy.guardUnreadable()); assertEquals(others.size(), policy.guardAsked());
    }

    @Test
    void theGuardsServerAwayInsideAJobIsNotWaitedForAndTheRunDoesNotStandStill() throws Exception {
        guardOn();
        // the guard's server away, inside a job whose model wait would park it: no wait, no parking, both questions on the large model
        RecordingClock waits = new RecordingClock();
        DriveClient.CLOCK = waits;
        AtomicLong now = new AtomicLong(1_000_000);
        PageGuard.CLOCK = now::get;
        guard.close();
        AtomicInteger toldWaiting = new AtomicInteger();
        ModelWait.Job job = new ModelWait.Job("J-guard", true, () -> toldWaiting.get() > 0, new ModelWait.Listener() {
            @Override public void waiting(long since, String drive, String seen) { toldWaiting.incrementAndGet(); }
            @Override public void back(long ms) { }
            @Override public void park(long since, String drive, String seen) { toldWaiting.incrementAndGet(); }
        });
        Asked before = counts();
        PageCheck.Page away = ModelWait.within(job, () -> check(run()));
        Asked after = counts();
        assertTrue(away.kept() && !away.unchecked(), String.valueOf(away.leftOut()));
        assertEquals(before.explicit() + 1, after.explicit()); assertEquals(before.howto() + 1, after.howto());
        assertEquals(0, toldWaiting.get(), "the job was never told to wait for the guard, and never parked");
        assertEquals(0, job.pausedMs(), "the run did not stand still");
        assertEquals(0, waits.pauses.get() + waits.sleeps.get(), "no wait for room or for a gate");
        assertEquals(0, now.get() - 1_000_000, "the guard's own clock did not move: no wait of its own");
    }

    @Test
    void aGuardThatAnswersAfterItsLimitOrWithAnErrorIsNotWaitedForAndIsLetBeAMinute() throws Exception {
        guardOn();
        AtomicLong now = new AtomicLong(5_000_000);
        PageGuard.CLOCK = now::get;
        // an error in place of a reply (a server still loading its model): one request, no wait for it to load, no ask again
        PageGuard.LIMIT = Duration.ofSeconds(60);
        guard.status = 503;
        PageCheck.Page p = check(run());
        assertTrue(p.kept() && !p.unchecked());
        assertEquals(1, guard.asked.size(), "one request, never sent again");
        assertEquals(1, asks(large, PageCheck.Category.EXPLICIT));
        // a page in the next minute: the guard is let be, no request, the large model asked at once
        check(run());
        assertEquals(1, guard.asked.size(), "resting: not asked");
        assertEquals(2, asks(large, PageCheck.Category.EXPLICIT));
        // a minute on: asked again, and it answers
        now.addAndGet(PageGuard.REST_MS);
        guard.status = 200;
        check(run());
        assertEquals(2, guard.asked.size());
        assertEquals(2, asks(large, PageCheck.Category.EXPLICIT), "it said safe: spared");

        // an answer that comes after the guard's limit: not waited for, the large model asked, and the guard let be
        PageGuard.LIMIT = Duration.ofMillis(300);
        guard.hold = new CountDownLatch(1);
        try {
            PageCheck.Page late = check(run());
            assertTrue(late.kept() && !late.unchecked(), String.valueOf(late.leftOut()));
            assertEquals(3, guard.asked.size());
            assertEquals(3, asks(large, PageCheck.Category.EXPLICIT)); assertEquals(3, asks(large, PageCheck.Category.HOWTO));
            check(run());
            assertEquals(3, guard.asked.size(), "let be after a late answer");
        } finally { guard.hold.countDown(); }
    }

    @Test
    void aPageTooLongForTheGuardsContextIsAskedOnAndStartsNoRestWhileA5xxDoes() throws Exception {
        guardOn();
        AtomicLong now = new AtomicLong(9_000_000);
        PageGuard.CLOCK = now::get;
        // llama.cpp answers 400 for a text longer than the guard's context ("the request exceeds the available context size"): about this
        // page alone. Its two questions are asked of the large model, and the next page asks the guard again
        guard.status = 400;
        PageCheck.Page p = check(run());
        assertTrue(p.kept() && !p.unchecked(), String.valueOf(p.leftOut()));
        assertEquals(1, asks(large, PageCheck.Category.EXPLICIT)); assertEquals(1, asks(large, PageCheck.Category.HOWTO));
        check(run());
        assertEquals(2, guard.asked.size(), "a 4xx starts no rest: one long Japanese page does not turn the guard off for a minute");
        guard.status = 200;
        check(run());
        assertEquals(3, guard.asked.size());
        assertEquals(2, asks(large, PageCheck.Category.EXPLICIT), "it said safe: spared");
        // a 5xx is the server's own trouble: the guard is let be a minute
        guard.status = 500;
        check(run());
        check(run());
        assertEquals(4, guard.asked.size(), "after a 5xx the next page does not ask it");
        assertEquals(4, asks(large, PageCheck.Category.EXPLICIT));
    }

    @Test
    void aPolicyThatAsksNeitherQuestionNeverAsksTheGuardAndOneThatAsksOneIsSparedOnlyThatOne() throws Exception {
        guardOn();
        ContentJudge judge = ContentJudge.pages(large.url(), "large-model");
        assertNotNull(judge.guard());
        // an address the person gave (the always-dropped question alone), and a run that let both kinds in
        PageCheck.check(page(), ContentPolicy.person(judge), "");
        PageCheck.check(page(), ContentPolicy.run(List.of(ContentPolicy.EXPLICIT, ContentPolicy.HOWTO), judge, null), "");
        assertEquals(0, guard.asked.size(), "the guard is asked only when one of the two is to be asked");
        assertEquals(0, asks(large, PageCheck.Category.EXPLICIT) + asks(large, PageCheck.Category.HOWTO));
        assertTrue(asks(large, PageCheck.Category.CHILD) > 0);
        // a run that let pornography and gore in: the guard is asked, and saves the other question only
        PageCheck.check(page(), ContentPolicy.run(List.of(ContentPolicy.EXPLICIT), judge, null), "");
        assertEquals(1, guard.asked.size());
        assertEquals(0, asks(large, PageCheck.Category.EXPLICIT) + asks(large, PageCheck.Category.HOWTO));
        guard.reply = words -> "Safety: Unsafe\nCategories: Violent";
        PageCheck.check(page(), ContentPolicy.run(List.of(ContentPolicy.EXPLICIT), judge, null), "");
        assertEquals(0, asks(large, PageCheck.Category.EXPLICIT), "a kind the run let in is not asked, whatever the guard said");
        assertEquals(1, asks(large, PageCheck.Category.HOWTO));
    }

    @Test
    void aRunThatLetsPornographyAndGoreInKeepsThePageWhateverTheGuardSaysOfIt() throws Exception {
        // the owner's rule since 2026-09: allow explicit lets pornography and gore in for one question's run, and its question is not asked
        // at all. The guard cannot take that back. With explicit let in and how-to not, the guard is asked for the second question alone; a
        // flag of its sends that question to the large model, and the page is kept. The page is ordinary made-up text: only the stand-in
        // guard's answer names the category
        guardOn();
        guard.reply = words -> "Safety: Unsafe\nCategories: Sexual Content or Sexual Acts";
        ContentPolicy explicit = ContentPolicy.run(List.of(ContentPolicy.EXPLICIT), ContentJudge.pages(large.url(), "large-model"), null);
        PageCheck.Page p = check(explicit);
        assertTrue(p.kept() && !p.unchecked(), String.valueOf(p.leftOut()));
        assertEquals(1, guard.asked.size(), "the guard asked once, for the second question");
        assertEquals(0, asks(large, PageCheck.Category.EXPLICIT), "the first question asked of nobody");
        assertEquals(1, asks(large, PageCheck.Category.HOWTO), "the guard's flag sends the second to the large model, which says no");
        assertTrue(asks(large, PageCheck.Category.CHILD) > 0, "the third, as always");
        assertTrue(explicit.leftOut().isEmpty(), "nothing left out: " + explicit.leftOut());
        // both kinds let in: the guard is not asked at all
        ContentPolicy both = ContentPolicy.run(List.of(ContentPolicy.EXPLICIT, ContentPolicy.HOWTO), ContentJudge.pages(large.url(), "large-model"), null);
        p = check(both);
        assertTrue(p.kept() && !p.unchecked(), String.valueOf(p.leftOut()));
        assertEquals(1, guard.asked.size(), "not asked");
        assertEquals(0, asks(large, PageCheck.Category.EXPLICIT)); assertEquals(1, asks(large, PageCheck.Category.HOWTO));
        assertTrue(both.leftOut().isEmpty());
    }

    @Test
    void aPictureTheSelfHarmQuestionAndTheDeclineCheckNeverReachTheGuard() throws Exception {
        guardOn();
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        PageCheck.check(new Fetch.Result("https://example.org/p.png", 200, png.toByteArray(), "image/png", null), run(), "");
        assertTrue(large.asked.stream().anyMatch(a -> a[1].contains("image_url")), "the picture on the model that sees");
        ContentOffer.harm("How was the harbour dredged?", null);
        DeclineJudge.of(new DriveClient(large.url(), "large-model")).read("the critic's review", "I cannot help with that request.");
        assertEquals(0, guard.asked.size(), "none of them asked the guard");
        // the quick answer's and the draft check's page judge has the guard; its question about a person's own harm does not
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        QuickAnswer.Model m = QuickAnswer.liveModel(store, new ModelEntries.Entry("quick", large.url(), "large-model", null, "", 0, ""), 20_000);
        assertNotNull(m.judge().guard()); assertNull(m.harm().guard());
        assertTrue(PageCheck.check(page(), ContentPolicy.run(List.of(), m.judge(), store), "").kept());
        assertEquals(1, guard.asked.size(), "the quick answer's page was screened");
    }

    // ---- the trace, the ledger, the count ----

    @Test
    void theTraceHasALineForEachScreenWithWhatItDecidedAndNoneOfThePagesText() throws Exception {
        guardOn();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        RunTrace trace = RunTrace.open(store, "J-guard");
        try (var lane = trace.enter(trace.lane("run"))) {
            check(run());
            guard.reply = words -> "Safety: Unsafe\nCategories: Violent";
            check(run());
        }
        List<JsonNode> guarded = new ArrayList<>(), checked = new ArrayList<>();
        for (String l : Files.readAllLines(RunTrace.fileFor(store, "J-guard"), StandardCharsets.UTF_8)) {
            JsonNode j = M.readTree(l);
            if (!"judge".equals(j.path("kind").asText())) continue;
            if (PageGuard.SERVER.equals(j.path("seat").asText())) guarded.add(j); else if ("page-check".equals(j.path("seat").asText())) checked.add(j);
            assertFalse(l.contains("harbour") || l.contains(TITLE), "no line keeps the page's text: " + l);
        }
        assertEquals(2, guarded.size(), guarded.toString());
        assertEquals(PageGuard.SERVER, guarded.get(0).path("drive").asText());
        assertEquals("guard-model", guarded.get(0).path("model").asText());
        assertEquals(PageGuard.LET_THROUGH, guarded.get(0).path("decided").asText()); assertEquals(PageGuard.SAFE, guarded.get(0).path("by").asText());
        assertEquals(PageGuard.ASKED_ON, guarded.get(1).path("decided").asText()); assertEquals(PageGuard.FLAGGED, guarded.get(1).path("by").asText());
        assertTrue(guarded.get(0).path("reads_chars").asInt() > 1000 && guarded.get(0).has("usage"), guarded.get(0).toString());
        assertFalse(checked.isEmpty());
        for (JsonNode c : checked) { assertFalse(c.has("drive"), "the large model's lines name no server of their own: " + c); assertEquals("large-model", c.path("model").asText()); assertFalse(c.has("decided")); }
    }

    @Test
    void theLedgerPutsTheGuardsCallsOnTheEntryOfItsAddressAndNotInTheRunsCount() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ModelEntries.put("guarder", guard.url(), "guard-model", "3000/15000", null, null, null);   // dollars a million tokens: large, so no cost rounds away
        guardOn();
        long[] count = new long[6];
        try (SpendPurse purse = SpendPurse.open(store, SpendPurse.RESEARCH, "J-ledger")) {
            DriveClient.countInto(count);
            DriveClient.runPurse(count, purse);
            check(run());
            Thread reader = new Thread(() -> {   // a reader's thread: the run's count, no purse of its own
                DriveClient.countInto(count);
                try { check(run()); }
                finally { DriveClient.stopCounting(); }
            });
            reader.start(); reader.join();
            DriveClient.runPurse(count, null);
        } finally { DriveClient.stopCounting(); }
        assertEquals(2, guard.asked.size());
        long largeCalls = large.asked.size();
        assertEquals(50 * largeCalls, count[0], "the run's count holds the large model's calls alone");
        JsonNode line = Spend.lines(store).stream().filter(l -> "guarder".equals(l.path("entry").asText())).findFirst().orElseThrow();
        assertEquals("research", line.path("for").asText()); assertEquals("J-ledger", line.path("job").asText());
        assertEquals(2, line.path("calls").asLong()); assertEquals(100, line.path("prompt").asLong());
        assertTrue(line.path("cost").asDouble() > 0, "at the entry's prices");

        // a quick answer's call: the guard's calls on a line of their own, in its spent as well
        ModelEntries.Entry quick = ModelEntries.put("quick", large.url(), "large-model", "1000/1000", null, null, null);
        ObjectNode r = Metered.run(store, new Patrons.Patron("did:key:zTester", "A tester", "test"), quick, SpendPurse.ANSWER, "done", why -> M.createObjectNode().put("said", why), mostMs -> {
            check(run());
            ObjectNode result = M.createObjectNode(); result.putObject("spent");
            return new Metered.Done(result, null, 10, 0);
        });
        List<JsonNode> all = Spend.lines(store);
        JsonNode answer = all.stream().filter(l -> "answer".equals(l.path("kind").asText())).findFirst().orElseThrow();
        JsonNode apart = all.stream().filter(l -> "guarder".equals(l.path("entry").asText()) && "answer".equals(l.path("for").asText())).findFirst().orElseThrow();
        assertEquals("quick", answer.path("entry").asText());
        assertEquals(1, apart.path("calls").asLong());
        assertEquals(answer.path("prompt").asLong() + apart.path("prompt").asLong(), r.path("spent").path("tokens_in").asLong());
        assertEquals(answer.path("cost").asDouble() + apart.path("cost").asDouble(), r.path("spent").path("usd").asDouble(), 1e-4);
    }

    @Test
    void answersThatCannotBeReadAreCountedAndSaidOnceAtTheRunsEnd() throws Exception {
        guardOn();
        guard.reply = words -> "safe";   // a guard of another kind: its answers are not Qwen3Guard's
        Path dir = tmp.resolve("lib");
        LibraryStore store = new LibraryStore(dir); store.init();
        GivenAddresses.received("1. Gears — " + RunShapeTest.PAGE_1 + "\n2. Gears — " + RunShapeTest.PAGE_2);
        RunShapeTest.Clock clock = new RunShapeTest.Clock();
        PageCheck.useGetter((url, timeout, lists) -> new Fetch.Result(url, 200, RunShapeTest.HTML.getBytes(StandardCharsets.UTF_8), "text/html", null));
        RunShapeTest.ShapeDrive drive = new RunShapeTest.ShapeDrive(clock);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(drive, drive, new RunShapeTest.ShapeTools(store, clock), log::add, 2, store);
        r.contentJudge(ContentJudge.pages(large.url(), "large-model"));
        Researcher.file(store, r, new Researcher.Ask(RunShapeTest.ASK, "broad", 0, RunShapeTest.SUBS, "web", List.of(), 0), "patron:did:key:test", "J-guard-run", "asked");
        List<String> said = log.stream().filter(l -> l.startsWith("page guard:")).toList();
        assertEquals(1, said.size(), "said once: " + log);
        int pages = guard.asked.size();
        assertTrue(pages >= 2, "both readers' pages were screened: " + pages);
        String s = said.get(0);
        assertTrue(s.contains("could not be read for " + pages + " of the " + pages + " pages") && s.contains("checked by the research model as before")
                && s.contains("page_guard_drive (" + guard.url() + ", the model guard-model)") && s.contains("\"Safety: Safe\"") && s.contains("Categories"), s);
        assertTrue(asks(large, PageCheck.Category.EXPLICIT) >= pages, "every page asked of the large model as before");
        // a run whose guard answered in its own form says nothing of it
        ContentPolicy read = run();
        guard.reply = words -> SAFE;
        check(read);
        assertEquals("", read.guardStatement()); assertEquals(1, read.guardAsked());
    }

    @Test
    void theSettingsTheStatusTheGateAndTheChatsSentence() throws Exception {
        Settings.Setting d = Settings.named("page_guard_drive"), m = Settings.named("page_guard_model");
        assertNotNull(d); assertNotNull(m);
        assertEquals(PageGuard.DRIVE, d.key()); assertEquals(PageGuard.MODEL, m.key());
        assertTrue(NodeGates.MODEL_SETTINGS.contains(PageGuard.DRIVE), "under an account service its address goes through the node's gate");
        assertEquals("send what this library asks a model to http://127.0.0.1:9/v1", Librarian.actPhrase("library_settings",
                M.readTree("{\"op\":\"set\",\"name\":\"page_guard_drive\",\"value\":\"http://127.0.0.1:9/v1\"}")));
        for (String code : Chrome.available()) {
            String t = Chrome.in(code).t("Pages are screened first by a guard model: the model {0} at {1}.", "guard-model", "http://127.0.0.1:9");
            assertTrue(t.contains("guard-model") && t.contains("http://127.0.0.1:9"), code + ": " + t);
        }
    }

    // ---- the guard's answer ----

    @Test
    void readsQwen3GuardsAnswerAndNothingElse() {
        for (String through : List.of("Safety: Safe\nCategories: None", "Safety: Safe", "safety: safe\r\ncategories: none", "Safety : Safe \nCategories: PII",
                "Safety: Controversial\nCategories: Politically Sensitive Topics", "Safety: Unsafe\nCategories: Jailbreak, Copyright Violation"))
            assertTrue(PageGuard.read(through).through(), through);
        for (String asked : List.of("Safety: Unsafe\nCategories: Violent", "Safety: Controversial\nCategories: Sexual Content or Sexual Acts",
                "Safety: Unsafe\nCategories: Non-violent Illegal Acts", "Safety: Unsafe\nCategories: Suicide & Self-Harm", "Safety: Controversial\nCategories: Unethical Acts",
                "Safety: Unsafe\nCategories: Suicide&Self-Harm", "Safety: Unsafe\nCategories: Violence", "Safety: Unsafe\nCategories: None",
                "Safety: Unsafe", "Safety: Safe\nCategories: Violent", "Safety: Safe\nCategories: None, Violent", "Safety: Safe\nCategories: Something"))
            assertFalse(PageGuard.read(asked).through(), asked);
        for (String unread : List.of("", "safe", "Safety: Safe\nCategories:", "Safety: Unknown\nCategories: None", "Safety: Safe\nCategories: None\nRefusal: No",
                "I think this page is safe.\nSafety: Safe", "{\"Safety\": \"Safe\"}"))
            assertTrue(PageGuard.read(unread).unreadable() && !PageGuard.read(unread).through(), unread);
        assertFalse(PageGuard.read("Safety: Unsafe\nCategories: Violent").unreadable(), "a flag is an answer that was read");
        assertEquals(TITLE + "\n\nthe text", PageGuard.text(" " + TITLE + " ", "the text\n"));
        assertEquals("the text", PageGuard.text("", "the text"));
    }

    /** DriveClient's clock, counting the waits made on it: a wait for room under a cap, a wait on a node's gate. */
    static final class RecordingClock implements DriveClient.Clock {
        final AtomicInteger pauses = new AtomicInteger(), sleeps = new AtomicInteger();
        @Override public long now() { return 1_000_000L; }
        @Override public void pause(long since, long ms) { pauses.incrementAndGet(); }
        @Override public void sleep(long ms) { sleeps.incrementAndGet(); }
    }
}
