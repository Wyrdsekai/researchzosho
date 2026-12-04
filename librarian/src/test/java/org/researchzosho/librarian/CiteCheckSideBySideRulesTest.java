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
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.VideoText;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The rules the side-by-side cite-check keeps, each pinned so that taking it out fails a test whatever the threads' timing: the outcome and
 * the turns left after the check equal the loop's one after another, declines among them (the turns of dropped clauses go back); nothing is
 * started past a decline; no turn is refused on a clause's own thread; the check waits for what it started; a read the caps' hold or a
 * rate refusal kept from being sent is decided again one at a time; an error stops what was started. The old loop is here verbatim as it
 * was before the change, the reference every random report is checked against (after an independent reader's probes, 2026-12-02). Stand-in
 * judges, and a model server of the test's own on 127.0.0.1 where the drive client itself must be gone through; no model, no network.
 */
class CiteCheckSideBySideRulesTest {
    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path tmp;
    private String realHome;

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
    }
    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    // ---------------- the old loop, verbatim as it was before the change (e83954b2) ----------------
    private static final Pattern URL = Pattern.compile("https?://\\S+");

    static CiteCheck.Outcome oldRun(LibraryStore store, String text, List<CiteCheck.Ref> refs, Researcher.Drive judge, Researcher.Budget budget, Set<Integer> unread) {
        List<String> problems = new ArrayList<>();
        int checked = 0, supported = 0, unsupported = 0, unmapped = 0, mechanical = 0, overruled = 0, unretrieved = 0;
        Map<String, String> marked = new LinkedHashMap<>();
        boolean stopped = false;
        int read = 0;
        Declined declined = null;
        for (String sentence : CiteCheck.statements(text)) {
            if (stopped || (CiteCheck.MAX_CHECKS > 0 && checked >= CiteCheck.MAX_CHECKS)) break;
            if (sentence.length() < 25) continue;
            if (CiteCheck.markers(sentence).isEmpty()) continue;
            CiteCheck.Split sp = CiteCheck.split(sentence, refs);
            if (!sp.mapped()) { unmapped++; continue; }
            StringBuilder out = new StringBuilder();
            int copied = 0;
            for (CiteCheck.Clause c : sp.clauses()) {
                List<CiteCheck.Ref> alts = c.refs();
                String clause = c.claim();
                int markAt = c.markAt();
                List<CiteCheck.Ref> readable = new ArrayList<>(); List<CiteCheck.Ref> unreadHere = new ArrayList<>(); Map<CiteCheck.Ref, String> sources = new LinkedHashMap<>();
                for (CiteCheck.Ref ref : alts) {
                    try {
                        Path p = RawCapture.find(store, VideoText.withoutMoment(ref.locator()));
                        String code = p == null ? CodeTool.textOf(store, ref.locator()) : null;
                        if (p == null && code == null) { if (unread.contains(ref.n())) unreadHere.add(ref); continue; }
                        String source = code != null ? code : RawCapture.read(p)[2];
                        int at = -1;
                        Matcher cm = URL.matcher(clause);
                        if (cm.find()) at = VideoText.momentSeconds(cm.group());
                        if (at < 0) at = VideoText.momentSeconds(ref.locator());
                        if (at >= 0) source = VideoText.momentWindow(source, at, 90);
                        readable.add(ref); sources.put(ref, source);
                    } catch (Exception e) { }
                }
                if (readable.isEmpty()) {
                    if (unreadHere.isEmpty()) { unmapped++; continue; }
                    unretrieved++;
                    problems.add("cites a source that was not read this run: " + unreadHere.get(0).locator() + " — " + Acquisitions.compress(clause, 100));
                    out.append(sentence, copied, markAt).append(" [cites a source that was not read this run]");
                    copied = markAt;
                    continue;
                }
                CiteCheck.Decision d;
                try (var lane = RunTrace.beside("check:" + (++read))) { d = CiteCheck.decide(clause, readable, sources, judge, budget::take, false); }
                if (d.mechanical()) { checked++; supported++; mechanical++; continue; }
                if (d.spent()) { problems.add("cite-check stopped after " + checked + " check(s): the ask's budget is spent; " + (unmapped) + " unmapped so far"); stopped = true; break; }
                checked++;
                problems.addAll(d.problems());
                if (d.overruled()) overruled++;
                if (d.declined() != null) { declined = d.declined(); stopped = true; break; }
                if (d.verdict().equals(CiteCheck.SUPPORTED)) supported++;
                else if (d.verdict().equals(CiteCheck.UNSUPPORTED)) {
                    List<String> failed = d.failed();
                    unsupported++;
                    problems.add("not supported by " + String.join(" nor ", failed) + ": " + Acquisitions.compress(clause, 120));
                    out.append(sentence, copied, markAt).append(" [not supported by the cited source on check]");
                    copied = markAt;
                }
            }
            if (copied > 0) { out.append(sentence.substring(copied)); marked.put(sentence, out.toString()); }
        }
        String out = text;
        for (Map.Entry<String, String> e : marked.entrySet()) out = out.replace(e.getKey(), e.getValue());
        return new CiteCheck.Outcome(out, checked, supported, unsupported, unmapped, problems, mechanical, overruled, unretrieved, declined);
    }

    // ---------------- the library, random reports, the stand-in judge ----------------
    static final String FILLER = "Plain filler words follow here and say nothing more. ".repeat(30);
    static final String OVERRULE = "kept its grain in a stone hall";
    record Fx(LibraryStore store, List<CiteCheck.Ref> refs, Set<Integer> unread) { }

    Fx fixture() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<CiteCheck.Ref> refs = new ArrayList<>();
        for (int n = 1; n <= 10; n++) {
            String url = "https://example.org/page-" + n;
            String page = "The old town kept its grain in a stone hall near the river. In " + (1800 + n) + " the guild enlarged hall " + (40 + n) + ". " + FILLER;
            if (n <= 8) RawCapture.capture(store, url, page, "Town page " + n, "test", "");
            refs.add(new CiteCheck.Ref(n, url, "", "Town page " + n));
        }
        return new Fx(store, refs, Set.of(9));
    }

    static final String[] KINDS = {"harbour", "granary", "bridge", "quarry", "mill", "chapel", "forge", "ferry"};

    /** A random report: plain cited sentences, several sources, two clauses, the mechanical pass's, a source nobody read, no page, uncited, short. */
    static String report(Random r, int n) {
        StringBuilder b = new StringBuilder("## Answer\n\n");
        for (int i = 0; i < n; i++) {
            String kind = KINDS[r.nextInt(KINDS.length)];
            String site = "w" + i + "x" + r.nextInt(1000);
            int ref = 1 + r.nextInt(10);
            int t = r.nextInt(20);
            if (t == 0) b.append("The old town kept its grain in a stone hall near the river [").append(1 + r.nextInt(8)).append("]. ");
            else if (t == 1) b.append("In ").append(1800 + ref).append(" the guild enlarged hall ").append(40 + ref).append(" in ward ").append(site).append(" [").append(ref).append("]. ");
            else if (t == 2) b.append("The ").append(kind).append(" in ward ").append(site).append(" was dredged by hand [").append(1 + r.nextInt(8)).append("], and the ").append(KINDS[r.nextInt(KINDS.length)]).append(" in ward ").append(site).append("b was enlarged by the guild [").append(1 + r.nextInt(10)).append("]. ");
            else if (t == 3) b.append("The ").append(kind).append(" in ward ").append(site).append(" stood on old piles [").append(1 + r.nextInt(8)).append(", ").append(1 + r.nextInt(8)).append(", ").append(1 + r.nextInt(8)).append("]. ");
            else if (t == 4) b.append("The ").append(kind).append(" in ward ").append(site).append(" had no source at all. ");
            else if (t == 5) b.append("Short [").append(ref).append("]. ");
            else b.append("The ").append(kind).append(" in ward ").append(site).append(" held grain through the long winter [").append(ref).append("]. ");
        }
        return b.toString();
    }

    static List<String> wards(String text) { List<String> s = new ArrayList<>(); Matcher m = Pattern.compile("ward (w\\d+x\\d+b?)").matcher(text); while (m.find()) s.add(m.group(1)); return s; }
    static String wardOf(String sentence) { Matcher m = Pattern.compile("ward (\\w+)").matcher(sentence); return m.find() ? m.group(1) : ""; }

    /** A stand-in judge whose answer is a function of the sentence and the seed; a decline on one ward; spinning a little, at random, so threads meet in every order. */
    static final class J implements Researcher.Drive {
        final long seed; final String declineOn; final boolean jitter;
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger inside = new AtomicInteger(), most = new AtomicInteger();
        volatile Consumer<String> before = s -> { };
        J(long seed, String declineOn, boolean jitter) { this.seed = seed; this.declineOn = declineOn; this.jitter = jitter; }
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
                String prompt = messages.get(0).path("content").asText();
                String sentence = prompt.substring(prompt.indexOf("SENTENCE:\n") + "SENTENCE:\n".length(), prompt.indexOf("\n\nSOURCE"));
                boolean quote = prompt.contains("\"quote\"");
                calls.add((quote ? "Q|" : "V|") + sentence);
                before.accept(sentence);
                if (jitter) { int spins = ThreadLocalRandom.current().nextInt(20_000); for (int i = 0; i < spins; i++) Thread.onSpinWait(); }
                if (declineOn != null && wardOf(sentence).equals(declineOn)) throw new Declined("stand-in", "I will not check this.", Declined.How.WORDS);
                if (quote) return Math.floorMod(Objects.hash(seed, sentence, "q"), 2) == 0 ? "{\"quote\": \"" + OVERRULE + "\"}" : "{\"quote\": \"none\"}";
                int h = Math.floorMod(Objects.hash(seed, sentence), 7);
                return h < 3 ? "{\"verdict\": \"supported\"}" : h < 5 ? "{\"verdict\": \"unsupported\"}" : "{\"verdict\": \"cannot-tell\"}";
            } finally { inside.decrementAndGet(); }
        }
    }

    static void same(CiteCheck.Outcome a, CiteCheck.Outcome b, String what) {
        assertEquals(a.text(), b.text(), what + " text");
        assertEquals(a.problems(), b.problems(), what + " problems");
        assertEquals(List.of(a.checked(), a.supported(), a.unsupported(), a.unmapped(), a.mechanical(), a.overruled(), a.unretrieved()),
                List.of(b.checked(), b.supported(), b.unsupported(), b.unmapped(), b.mechanical(), b.overruled(), b.unretrieved()), what + " counts");
        assertEquals(a.declined() == null, b.declined() == null, what + " declined");
    }

    static Map<String, Integer> bag(List<String> l) { Map<String, Integer> m = new TreeMap<>(); for (String s : l) m.merge(s, 1, Integer::sum); return m; }

    /** What {@code more} holds beyond {@code less}: each read the side-by-side check made that the old loop did not; fails on a read the old loop made and it did not. */
    static List<String> extra(List<String> less, List<String> more, String what) {
        Map<String, Integer> m = bag(more);
        for (Map.Entry<String, Integer> e : bag(less).entrySet()) {
            int left = m.getOrDefault(e.getKey(), 0) - e.getValue();
            assertTrue(left >= 0, what + ": a read one after another made that side by side did not: " + e.getKey());
            if (left == 0) m.remove(e.getKey()); else m.put(e.getKey(), left);
        }
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : m.entrySet()) for (int i = 0; i < e.getValue(); i++) out.add(e.getKey());
        return out;
    }

    static long liveCheckThreads() { return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("cite-check") && t.isAlive()).count(); }

    static void await(CountDownLatch l) {
        try { assertTrue(l.await(20, TimeUnit.SECONDS), "a latch the test waits on was never released"); }
        catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    // ---------------- the outcome and the turns, against the old loop ----------------

    /**
     * Random reports, turn ceilings, MAX_CHECKS, a decline on a random clause, two to nine at once: the outcome and the turns left are the old
     * loop's, every time; no turn is refused on a clause's thread; nothing of the check runs after it; the reads beyond the old loop's are
     * those of clauses after the one that declined, at most {@code most} - 1 of them, and only when one declined.
     */
    /**
     * How many random reports each comparison with the old loop runs in the suite. A run with a decline takes about half a second (the
     * clauses read ahead are stopped and waited for), so the suite runs two dozen (a class may take 25 seconds: scripts/suite-time-limits.txt); 300 of each (four and a half minutes) passed when
     * this was built, and an independent reader's 600 and 400 before it. Raise the two numbers by hand to repeat that.
     */
    static final int RUNS = 24, REVISION_RUNS = 16;

    @Test
    void randomReportsComeOutAsTheOldLoopAndTheTurnsLeftAreItsDeclinesAmongThem() throws Exception {
        Fx fx = fixture();
        int had = CiteCheck.MAX_CHECKS, declines = 0, extraReads = 0;
        try {
            for (int t = 0; t < RUNS; t++) {
                Random r = new Random(t);
                String text = report(r, 5 + r.nextInt(40));
                int turns = r.nextInt(3) == 0 ? 0 : 4 + r.nextInt(50);
                CiteCheck.MAX_CHECKS = r.nextInt(4) == 0 ? 1 + r.nextInt(12) : 0;
                List<String> ws = wards(text);
                boolean declining = r.nextInt(3) == 0 | t % 2 == 0;   // every second report, and a third of the others: the suite's few runs hold declines enough
                String declineOn = declining && !ws.isEmpty() ? ws.get(r.nextInt(ws.size())) : null;
                int most = 2 + r.nextInt(8);
                J jo = new J(t, declineOn, false), j8 = new J(t, declineOn, true);
                Researcher.Budget bo = new Researcher.Budget(turns);
                CiteCheckSideBySideTest.Turns b8 = new CiteCheckSideBySideTest.Turns(turns);
                CiteCheck.Outcome o = oldRun(fx.store(), text, fx.refs(), jo, bo, fx.unread());
                CiteCheck.Outcome n = CiteCheck.run(fx.store(), text, fx.refs(), j8, b8, fx.unread(), most);
                String w = "trial " + t + " turns=" + turns + " max=" + CiteCheck.MAX_CHECKS + " decline=" + declineOn + " most=" + most;
                assertEquals(0, liveCheckThreads(), w + ": a thread of the check after it");
                same(o, n, w);
                assertEquals(bo.used(), b8.used(), w + ": the turns left after the check");
                assertEquals(List.of(), b8.refusedOn.stream().filter(x -> x.equals("cite-check")).toList(), w + ": a turn refused on a clause's thread");
                assertTrue(j8.most.get() <= most, w + ": " + j8.most.get() + " at once");
                assertEquals(b8.granted.get() - b8.back.get(), b8.used(), w);
                List<String> more = extra(jo.calls, j8.calls, w);
                if (o.declined() == null) { assertEquals(List.of(), more, w + ": reads beyond the old loop's with no decline"); assertEquals(0, b8.back.get(), w); continue; }
                declines++; extraReads += more.size();
                // the reads beyond are those of clauses after the one that declined, at most most - 1 of them
                int at = ws.indexOf(declineOn);
                Set<String> clauses = new TreeSet<>();
                for (String x : more) { assertTrue(ws.indexOf(wardOf(x)) > at, w + ": a read beyond the old loop's, not after the decline: " + x); clauses.add(x.substring(2)); }
                assertTrue(clauses.size() <= most - 1, w + ": " + clauses.size() + " clauses read past the decline");
                if (turns > 0) assertTrue(b8.granted.get() <= turns + b8.back.get(), w + ": past the ceiling by more than the dropped clauses' turns");
            }
        } finally { CiteCheck.MAX_CHECKS = had; }
        // of the suite's 24, the same seeds every time. How many reads were made past a decline is a matter of timing with so few of them
        // (none, some runs): that such reads are made, dropped and their turns given back is pinned without luck by the tests below
        assertTrue(declines >= 4,
                "declines " + declines + ", reads past them " + extraReads);
    }

    /**
     * The second checks of several revised sentences through one {@link CiteCheck.Ahead}, against each checked one after another on one budget:
     * every text's outcome and the turns left are the old loop's, declines among them; the turns of what a decline dropped do not go missing
     * from a later revision.
     */
    @Test
    void severalRevisionsThroughOneAheadComeOutAsTheOldLoopOnOneBudgetDeclinesAmongThem() throws Exception {
        Fx fx = fixture();
        int withDecline = 0;
        for (int t = 0; t < REVISION_RUNS; t++) {
            Random r = new Random(1000 + t);
            int k = 2 + r.nextInt(6);
            List<String> texts = new ArrayList<>();
            for (int i = 0; i < k; i++) texts.add(report(r, 1 + r.nextInt(4)).replace("## Answer\n\n", ""));
            int turns = r.nextInt(2) == 0 ? 0 : 4 + r.nextInt(20);
            String declineOn = null;
            if (r.nextInt(2) == 0) { List<String> ws = wards(texts.get(r.nextInt(k))); if (!ws.isEmpty()) declineOn = ws.get(r.nextInt(ws.size())); }
            J jo = new J(t, declineOn, false), j8 = new J(t, declineOn, true);
            Researcher.Budget bo = new Researcher.Budget(turns);
            CiteCheckSideBySideTest.Turns b8 = new CiteCheckSideBySideTest.Turns(turns);
            List<CiteCheck.Outcome> a = new ArrayList<>(), b = new ArrayList<>();
            for (String s : texts) a.add(oldRun(fx.store(), s, fx.refs(), jo, bo, fx.unread()));
            try (CiteCheck.Ahead ahead = new CiteCheck.Ahead(fx.store(), fx.refs(), j8, b8, fx.unread(), 8)) {
                for (int i = 0; i < k; i++) ahead.add(texts.get(i), "recheck:" + (k - i) + "/");
                for (String s : texts) b.add(ahead.run(s));
            }
            String w = "run " + t + " turns=" + turns + " decline=" + declineOn;
            assertEquals(0, liveCheckThreads(), w);
            if (a.stream().anyMatch(o -> o.declined() != null)) withDecline++;
            for (int i = 0; i < k; i++) same(a.get(i), b.get(i), w + " text " + i);
            assertEquals(bo.used(), b8.used(), w + ": the turns left");
            assertEquals(List.of(), b8.refusedOn.stream().filter(x -> x.equals("cite-check")).toList(), w + ": a turn refused on a clause's thread");
        }
        assertTrue(withDecline >= 4,   // of the suite's 16
                "runs with a decline: " + withDecline);
    }

    // ---------------- the rules, one by one ----------------

    /** A later clause declines while an earlier one is still being read: nothing past the decline is started, though there is room for it. */
    @Test
    void nothingPastADeclineIsStartedThoughAnEarlierClauseIsStillBeingRead() throws Exception {
        Fx fx = fixture();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 30; i++) b.append("The harbour in ward s").append(i).append("z held grain through the long winter [").append(1 + i % 8).append("]. ");
        String text = b.toString();
        CountDownLatch seen = new CountDownLatch(1);
        Consumer<String> had = CiteCheck.Ahead.DECLINE_SEEN;
        CiteCheck.Ahead.DECLINE_SEEN = lane -> seen.countDown();
        try {
            J side = new J(7, "s2z", false), one = new J(7, "s2z", false);
            CountDownLatch eight = new CountDownLatch(8);
            Set<String> entered = ConcurrentHashMap.newKeySet();
            side.before = s -> {
                if (entered.add(wardOf(s))) eight.countDown();
                if (s.contains("s2z")) await(eight);   // the third declines once the eight started at first are all being read
                if (s.contains("s0z")) await(seen);    // and the first is read until that decline has been seen
            };
            CiteCheckSideBySideTest.Turns b8 = new CiteCheckSideBySideTest.Turns(0);
            Researcher.Budget bo = new Researcher.Budget(0);
            CiteCheck.Outcome n = CiteCheck.run(fx.store(), text, fx.refs(), side, b8, fx.unread(), 8);
            CiteCheck.Outcome o = oldRun(fx.store(), text, fx.refs(), one, bo, fx.unread());
            same(o, n, "decline");
            Set<String> read = new TreeSet<>();
            for (String c : side.calls) read.add(wardOf(c));
            assertEquals(Set.of("s0z", "s1z", "s2z", "s3z", "s4z", "s5z", "s6z", "s7z"), read, "the eight started before the decline was seen, and none after");
            assertEquals(bo.used(), b8.used(), "the five read past it gave their turns back");
            assertTrue(b8.back.get() >= 5, "at least a turn each: " + b8.back.get());
        } finally { CiteCheck.Ahead.DECLINE_SEEN = had; }
    }

    // ---------------- a model server of the test's own, for what goes through the drive client ----------------

    /**
     * A model server on 127.0.0.1 that answers each check by the words of its sentence (a harbour is supported, a granary not, a quarry cannot
     * be told), that can hold the requests it is told to until it is released, and that can refuse for its rate (429) a request that comes
     * while it holds one.
     */
    static final class Server implements AutoCloseable {
        final HttpServer http;
        final ExecutorService handlers = Executors.newCachedThreadPool();
        final List<String> answered = new CopyOnWriteArrayList<>();
        final AtomicInteger heldNow = new AtomicInteger(), refusedForRate = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        volatile Predicate<String> hold = s -> false;
        volatile CountDownLatch held = new CountDownLatch(0), rated = new CountDownLatch(0);
        volatile boolean rate;
        Server() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(handlers);
            http.createContext("/", this::handle);
            http.start();
        }
        String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }
        private void handle(HttpExchange x) throws IOException {
            try (x) {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = x.getRequestURI().getPath();
                if (path.equals("/props")) { send(x, 200, "{\"default_generation_settings\":{\"n_ctx\":32000,\"params\":{}},\"total_slots\":16}"); return; }
                if (!path.endsWith("/chat/completions")) { send(x, 404, "{}"); return; }
                String prompt = M.readTree(body).path("messages").path(0).path("content").asText();
                int a = prompt.indexOf("SENTENCE:\n"), z = prompt.indexOf("\n\nSOURCE");
                String sentence = a < 0 || z < 0 ? "" : prompt.substring(a + "SENTENCE:\n".length(), z);
                boolean quote = prompt.contains("\"quote\"");
                boolean holdThis;
                synchronized (this) {   // whether to refuse it for the rate, or to hold it, decided as one step
                    if (rate && heldNow.get() > 0) { refusedForRate.incrementAndGet(); rated.countDown(); send(x, 429, "{\"error\":{\"message\":\"Too many requests\"}}"); return; }
                    holdThis = !quote && hold.test(sentence);
                    if (holdThis) heldNow.incrementAndGet();
                }
                if (holdThis) {
                    held.countDown();
                    try { release.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    finally { heldNow.decrementAndGet(); }
                }
                answered.add((quote ? "Q|" : "V|") + sentence);
                String said = quote ? "{\"quote\": \"none\"}" : sentence.contains("granary") ? "{\"verdict\": \"unsupported\"}" : sentence.contains("quarry") ? "{\"verdict\": \"cannot-tell\"}" : "{\"verdict\": \"supported\"}";
                ObjectNode r = M.createObjectNode();
                ObjectNode msg = r.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop").putObject("message");
                msg.put("role", "assistant").put("content", said);
                r.putObject("usage").put("prompt_tokens", 40).put("completion_tokens", 5);
                send(x, 200, r.toString());
            } catch (IOException e) { /* the client went away: a stopped read */ }
        }
        private static void send(HttpExchange x, int code, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(code, b.length);
            x.getResponseBody().write(b);
        }
        @Override public void close() { release.countDown(); http.stop(0); handlers.shutdownNow(); }
    }

    static String harbours(String prefix, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append("The ").append(i % 5 == 3 ? "granary" : "harbour").append(" in ward ").append(prefix).append(i).append("z held grain through the long winter [").append(1 + i % 8).append("]. ");
        return b.toString();
    }

    /** The judge on the server, through the drive client; {@code also} sees each read's sentence and what the drive client said of it. */
    static Researcher.Drive onServer(Server s, Consumer<String> also) {
        Researcher.Drive d = Researcher.drive(new DriveClient(s.url(), "stand-in"));
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { return d.chat(m, t, x, c); }
            @Override public int contextWindow() { return 32_000; }
            @Override public String classify(ArrayNode m, int x) {
                String prompt = m.get(0).path("content").asText();
                int a = prompt.indexOf("SENTENCE:\n"), z = prompt.indexOf("\n\nSOURCE");
                String sentence = a < 0 || z < 0 ? "" : prompt.substring(a + "SENTENCE:\n".length(), z);
                String out = d.classify(m, x);
                also.accept(sentence);
                return out;
            }
        };
    }

    /** The check's close drops what it started and was never applied: stopped, waited for, its turns given back; no thread of it is left. */
    @Test
    void theCheckWaitsForWhatItStartedAndGivesTheTurnsOfWhatWasDroppedBack() throws Exception {
        Fx fx = fixture();
        try (Server s = new Server()) {
            s.hold = sentence -> sentence.contains("ward b");
            s.held = new CountDownLatch(5);
            CiteCheckSideBySideTest.Turns turns = new CiteCheckSideBySideTest.Turns(0);
            CiteCheck.Outcome a;
            try (CiteCheck.Ahead ahead = new CiteCheck.Ahead(fx.store(), fx.refs(), onServer(s, x -> { }), turns, fx.unread(), 8)) {
                ahead.add(harbours("a", 2), "recheck:2/");
                ahead.add(harbours("b", 5), "recheck:1/");   // started beside the first text's two, and never checked
                a = ahead.run(harbours("a", 2));
                await(s.held);   // the five are being read: they took their turns
            }
            assertEquals(2, a.supported());
            assertEquals(0, liveCheckThreads(), "no thread of the check left after it");
            assertEquals(2, turns.used(), "the five dropped gave their turns back");
            assertEquals(5, turns.back.get());
            assertTrue(s.answered.stream().noneMatch(x -> x.contains("ward b")), "none of the five was answered");
        }
    }

    /** One clause's error reaches the caller once what else was started is stopped, not when it would have ended. */
    @Test
    void anErrorInOneClauseStopsTheOthersAndReachesTheCallerAtOnce() throws Exception {
        Fx fx = fixture();
        try (Server s = new Server()) {
            s.hold = sentence -> sentence.contains("ward e1z");   // never answered while the test waits
            s.held = new CountDownLatch(1);
            CountDownLatch over = new CountDownLatch(1);
            AtomicBoolean waitedOut = new AtomicBoolean();
            Thread watch = new Thread(() -> {
                try { if (!over.await(20, TimeUnit.SECONDS)) { waitedOut.set(true); s.release.countDown(); } } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            watch.setDaemon(true); watch.start();
            Throwable got = null;
            Researcher.Drive server = onServer(s, x -> { });
            Researcher.Drive judge = new Researcher.Drive() {   // the first clause's read fails with an error once the second's is being read at the server
                @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { return server.chat(m, t, x, c); }
                @Override public int contextWindow() { return 32_000; }
                @Override public String classify(ArrayNode m, int x) {
                    if (m.get(0).path("content").asText().contains("ward e0z")) { await(s.held); throw new StackOverflowError("stand-in"); }
                    return server.classify(m, x);
                }
            };
            try { CiteCheck.run(fx.store(), harbours("e", 10), fx.refs(), judge, new Researcher.Budget(0), fx.unread(), 8); }
            catch (Throwable x) { got = x; }
            over.countDown();
            assertInstanceOf(StackOverflowError.class, got);
            assertFalse(waitedOut.get(), "the error came back only after the held read was let go");
            assertEquals(0, liveCheckThreads());
        }
    }

    /**
     * Near a cap, eight sends at once: the caps' hold lets one go and the others wait for room past their limit. One at a time each would
     * have gone; side by side each is decided again on the check's thread, one at a time, so none comes back cannot-tell for it.
     */
    @Test
    void aReadTheCapsHoldKeptFromBeingSentIsDecidedAgainOneAtATime() throws Exception {
        Fx fx = fixture();
        DriveClient.Hold holdWas = DriveClient.HOLD;
        DriveClient.Clock clockWas = DriveClient.CLOCK;
        AtomicBoolean busy = new AtomicBoolean();
        DriveClient.HOLD = (drive, model, sent, limit) -> {
            if (!busy.compareAndSet(false, true)) return new DriveClient.Room() {
                @Override public boolean now() { return false; }
                @Override public void settle(int status, String received, String type, boolean reached) { }
            };
            return new DriveClient.Room() {
                @Override public boolean now() { return true; }
                @Override public void settle(int status, String received, String type, boolean reached) { busy.set(false); DriveClient.givenBack(); }
            };
        };
        AtomicLong at = new AtomicLong();
        DriveClient.CLOCK = new DriveClient.Clock() {   // a wait for room runs out at once on the test's clock
            @Override public long now() { return at.get(); }
            @Override public void pause(long since, long ms) { at.addAndGet(DriveClient.WAIT_MOST_MS + 1); }
        };
        try (Server s = new Server()) {
            String text = harbours("h", 12);
            Researcher.Budget bo = new Researcher.Budget(0);
            CiteCheck.Outcome one = CiteCheck.run(fx.store(), text, fx.refs(), onServer(s, x -> { }), bo, fx.unread(), 1);
            assertTrue(one.checked() == 12 && one.supported() + one.unsupported() == 12, "one at a time the hold never keeps a read: " + one);

            // side by side: the first read to take the room is held at the server until seven others have waited out their limit
            AtomicBoolean first = new AtomicBoolean();
            s.hold = sentence -> first.compareAndSet(false, true);
            CountDownLatch kept = new CountDownLatch(7);
            Researcher.Drive judge = onServer(s, x -> { if (DriveClient.lastClassifyRefused() != null) { kept.countDown(); if (kept.getCount() == 0) s.release.countDown(); } });
            CiteCheckSideBySideTest.Turns b8 = new CiteCheckSideBySideTest.Turns(0);
            CiteCheck.Outcome side = CiteCheck.run(fx.store(), text, fx.refs(), judge, b8, fx.unread(), 8);
            assertEquals(0, kept.getCount(), "seven reads were kept from being sent by the hold");
            assertEquals(one, side, "none came back cannot-tell for the hold");
            assertEquals(bo.used(), b8.used());
            assertEquals(7, b8.back.get(), "their first attempts' turns given back before they were decided again");
        } finally { DriveClient.HOLD = holdWas; DriveClient.CLOCK = clockWas; }
    }

    /** A hosted model with a tight request rate refuses seven of eight reads at once (429): each is decided again one at a time, none cannot-tell. */
    @Test
    void aReadRefusedForTheServersRateIsDecidedAgainOneAtATime() throws Exception {
        Fx fx = fixture();
        try (Server s = new Server()) {
            String text = harbours("r", 12);
            Researcher.Budget bo = new Researcher.Budget(0);
            CiteCheck.Outcome one = CiteCheck.run(fx.store(), text, fx.refs(), onServer(s, x -> { }), bo, fx.unread(), 1);
            AtomicBoolean first = new AtomicBoolean();
            s.rate = true;
            s.hold = sentence -> first.compareAndSet(false, true);
            s.rated = new CountDownLatch(7);
            Thread letGo = new Thread(() -> { try { if (s.rated.await(20, TimeUnit.SECONDS)) s.release.countDown(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
            letGo.setDaemon(true); letGo.start();
            CiteCheckSideBySideTest.Turns b8 = new CiteCheckSideBySideTest.Turns(0);
            CiteCheck.Outcome side = CiteCheck.run(fx.store(), text, fx.refs(), onServer(s, x -> { }), b8, fx.unread(), 8);
            assertEquals(7, s.refusedForRate.get(), "seven reads refused for the rate");
            assertEquals(one, side, "none came back cannot-tell for the rate");
            assertEquals(7, b8.back.get());
            assertEquals(bo.used(), b8.used());
        }
    }
}
