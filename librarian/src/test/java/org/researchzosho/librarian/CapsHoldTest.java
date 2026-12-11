package org.researchzosho.librarian;

import org.researchzosho.files.OnDisk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;
import org.researchzosho.drive.anthropic.Anthropic;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The caps' hold (0.8.5): the most a send may cost is put aside before it goes, against every cap that applies, by one rule; sends made at
 * once see each other; a send whose most would pass a cap is not made, and one that only other sends' holds leave no room for waits for
 * them (the caller's wait, never the gate's); every priced send of a library with a store settles one row there, metered or not, in a job
 * or not, on any thread; the store counts and the ledger records, and the two are never reconciled. And what a person is told before a run
 * starts. A stand-in model server of the test's own, no paid call; no test waits on time: the waits run on a clock the test owns, and go
 * on at the give-back itself.
 */
class CapsHoldTest {
    static final ObjectMapper M = new ObjectMapper();
    String home;
    LibraryStore store;
    HttpServer model;
    final List<Runnable> after = new ArrayList<>();
    final DriveClient.Clock clockWas = DriveClient.CLOCK;
    final Clock monthClockWas = Spend.CLOCK;
    final long waitMostWas = DriveClient.WAIT_MOST_MS, personWaitWas = DriveClient.PERSON_WAIT_MS;
    final ProviderLeft.Wait waitWas = ProviderLeft.WAIT;

    /** A stand-in model: each call answers ten tokens read and ten written; the first {@code held} calls wait for {@link #release}. */
    final AtomicInteger calls = new AtomicInteger(), now = new AtomicInteger(), most = new AtomicInteger();
    volatile int held = 0, status = 200, failAfter = -1;
    final CountDownLatch release = new CountDownLatch(1), arrived = new CountDownLatch(1);
    /** Bodies the stand-in answers with first, one a call, before its plain answer. */
    final Queue<String> bodies = new ConcurrentLinkedQueue<>();
    static final String OK = "{\"id\":\"c\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":10,\"total_tokens\":20}}";

    void startModel() throws IOException {
        model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        model.setExecutor(Executors.newCachedThreadPool());
        model.createContext("/", this::answer);
        model.start();
    }

    /** The headers each chat request reached the stand-in with. */
    final List<Map<String, List<String>>> heard = new CopyOnWriteArrayList<>();

    private void answer(HttpExchange x) throws IOException {
        x.getRequestBody().readAllBytes();
        if (x.getRequestURI().getPath().endsWith("/chat/completions")) heard.add(Map.copyOf(x.getRequestHeaders()));
        String b;
        int code = 200;
        if (!x.getRequestURI().getPath().endsWith("/chat/completions")) b = "{\"object\":\"list\",\"data\":[{\"id\":\"stand-in\"}]}";
        else {
            int n = calls.incrementAndGet();
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            try {
                arrived.countDown();
                if (n <= held) { try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                code = failAfter >= 0 && n > failAfter ? 402 : status;
                String first = bodies.poll();
                b = first != null ? first : code == 402 ? "{\"error\":{\"message\":\"Insufficient credits. Add more using https://example.org/credits\",\"code\":402}}" : code != 200 ? "{\"error\":{\"message\":\"no\"}}" : OK;
            } finally { now.decrementAndGet(); }
        }
        byte[] out = b.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(code, out.length);
        try (OutputStream o = x.getResponseBody()) { o.write(out); }
    }

    String url() { return "http://127.0.0.1:" + model.getAddress().getPort(); }

    /** A library of the test's own, its settings in a home of its own, and its sends held as the service holds them. */
    void library(Path tmp) throws Exception {
        home = System.getProperty("user.home");
        System.setProperty("user.home", QuietHome.quiet(tmp.resolve("home")).toString()); Config.invalidate();
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        startModel();
        Config.set(DriveClient.hostKeySetting("127.0.0.1"), "made-up-test-key");   // a key kept for its host: a paid model, as a phone counts one
        SpendPurse.outsideWork(store);
        Holds.serve(store);
        TestClock never = new TestClock();
        never.forward = true;   // a send that waits when no test means it to runs out at once on the test's clock, and fails its test, never ten minutes of time
        DriveClient.CLOCK = never;
    }

    @AfterEach void end() throws Exception {
        for (Runnable r : after) r.run();
        OutsideServices.HTTP = OutsideServices::send; ProviderLeft.WAIT = waitWas; ProviderLeft.NOW = System::currentTimeMillis; ProviderLeft.forget();
        Checkpoint.CAPPED = id -> false; Jobs.ENDED = id -> { };
        DriveClient.CLOCK = clockWas; Spend.CLOCK = monthClockWas;
        DriveClient.WAIT_MOST_MS = waitMostWas; DriveClient.PERSON_WAIT_MS = personWaitWas;
        Holds.CAP_JOB = (j, s) -> false;
        DriveClient.HOLD = null;
        DriveClient.stopCounting(); DriveClient.useFor(null); DriveClient.streamHere(null); Spend.PHONE.remove();
        if (store != null) { SpendPurse.outsideWorkEnds(store); Holds.close(store); }
        if (model != null) model.stop(0);
        if (home != null) { System.setProperty("user.home", home); Config.invalidate(); }
    }

    static ArrayNode hello() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "hello"); return m; }

    /** The most a hello of this test may cost on {@code e}, as the hold counts it. */
    static long micros(double dollars) { return Math.round(dollars * 1_000_000); }

    static long helloMost(ModelEntries.Entry e, int out, String url) {
        ObjectNode body = M.createObjectNode(); body.put("model", "stand-in"); body.set("messages", hello()); body.put("max_tokens", out); body.put("temperature", 0.7); body.put("stream", false);
        return Holds.mostMicros(e, url, false, null, Holds.mostRead(body), Holds.mostWritten(body));
    }

    /** What the store has spent this month on an entry, as its caps count it, and what sends in flight hold. */
    long storeSpent(String entry) throws IOException { return Holds.storeOf(store).entryMonth(entry, Holds.month()).spent(); }
    long storeHolding(String entry) throws IOException { return Holds.storeOf(store).entryMonth(entry, Holds.month()).holding(); }

    /** Every row the store keeps: its totals and its holds in flight. */
    long rows() throws IOException { return Holds.storeOf(store).rows(); }

    /** A clock of the test's own: its time moves only when the test says; a pause waits for the next give-back, or moves the time on. */
    static final class TestClock implements DriveClient.Clock {
        final AtomicLong at = new AtomicLong(1_000_000);
        final AtomicInteger pauses = new AtomicInteger();
        volatile boolean forward = false;
        final CountDownLatch paused = new CountDownLatch(1);
        @Override public long now() { return at.get(); }
        @Override public void pause(long since, long ms) throws InterruptedException {
            pauses.incrementAndGet(); paused.countDown();
            if (forward) { at.addAndGet(ms); return; }
            assertTrue(DriveClient.awaitGiveBack(since, 5_000), "a send that waits goes on when a hold is given back");
        }
        @Override public void sleep(long ms) throws InterruptedException { slept.add(ms); pause(DriveClient.givenBackCount(), ms); }
        final List<Long> slept = new CopyOnWriteArrayList<>();
    }

    // ---- what a send may cost at most ----

    @Test
    void aCallIsReadAsTokensByTheKindOfEachCharacterAndAPictureBySize() {
        assertEquals(5, Holds.textTokens("12345"), "a digit a token");
        assertEquals(5, Holds.textTokens("hello world!"), "plain ASCII: a token for every 2.4 characters, rounded up");
        assertEquals(9, Holds.textTokens("日本語の文章"), "a Japanese character a token and a half");
        assertEquals(2, Holds.textTokens("ой"), "a character of two bytes a token");
        // a picture of 300 by 200 pixels, its first bytes only: read by its size, never by the length of its base64
        byte[] png = new byte[33 + 40_000];
        byte[] head = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13, 'I', 'H', 'D', 'R', 0, 0, 1, 44, 0, 0, 0, (byte) 200};
        System.arraycopy(head, 0, png, 0, head.length);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);
        assertEquals((long) Math.ceil(300 * 200 / 750.0) + 100, Holds.pictureTokens(url));
        ObjectNode body = M.createObjectNode();
        body.putArray("messages").addObject().put("role", "user").putArray("content").addObject().put("type", "image_url").putObject("image_url").put("url", url);
        assertTrue(Holds.mostRead(body) < 300, "a picture of 53 KB of base64 is some 180 tokens, not 13,000: " + Holds.mostRead(body));
        assertEquals(64, Holds.mostWritten(M.createObjectNode().put("max_tokens", 64)));
        assertEquals(DriveClient.OUTPUT_UNSAID, Holds.mostWritten(M.createObjectNode()), "a call that says nothing: the program's own most");
        assertEquals("Hello there", Holds.textOf("data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"there\"}}]}\n\ndata: [DONE]\n", "text/event-stream"),
                "a stream's answer is read by its words, not by its framing");
    }

    // ---- the rule, in the store ----

    @Test
    void twoCallsThatTogetherPassACapOneStartsTheOtherWaitsAndOneWhoseOwnMostPassesItStops(@TempDir Path tmp) throws Exception {
        try (AccountStore s = AccountStore.open(tmp.resolve("a.db").toString())) {
            String month = AccountStore.month(System.currentTimeMillis());
            String first = s.reserve("acct", "use_1", 60_000, 100_000, -1, month);
            assertFalse(first.startsWith("!") || first.startsWith("~"), first);
            assertEquals("~use", s.reserve("acct", "use_1", 60_000, 100_000, -1, month), "the second call waits: the first's hold leaves no room for it now");
            assertEquals("!use", s.reserve("acct", "use_1", 120_000, 100_000, -1, month), "a call whose own most passes the cap stops the work");
            s.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), "acct", "lib", "use_1", "model", "operator", "default", 1, 0, 1, 1, 0, 10_000, false)));
            s.unreserve(first);   // the first ended: it cost a tenth of what it held
            String second = s.reserve("acct", "use_1", 60_000, 100_000, -1, month);
            assertFalse(second.startsWith("!") || second.startsWith("~"), "now it starts: $0.01 spent and its $0.06 are within $0.10: " + second);
            s.unreserve(second);
            s.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), "acct", "lib", "use_1", "model", "operator", "default", 1, 0, 1, 1, 0, 50_000, false)));
            assertEquals("!use", s.reserve("acct", "use_1", 60_000, 100_000, -1, month), "$0.06 spent: a call of $0.06 would pass $0.10, and is not made");
            assertEquals("!month", s.reserve("acct", "use_2", 60_000, -1, 100_000, month), "and the account's month holds the same way");
        }
    }

    // ---- the caller's wait ----

    /** A hold of the test's own: no room while {@code busy}, then room; it counts what was settled. */
    static final class StubHold implements DriveClient.Hold {
        final AtomicBoolean busy = new AtomicBoolean(true);
        final AtomicInteger settled = new AtomicInteger();
        @Override public DriveClient.Room before(String drive, String model, String sent, Duration limit) {
            boolean go = !busy.get();
            return new DriveClient.Room() {
                @Override public boolean now() { return go; }
                @Override public String waitedSaid(long waitedMs) { return "background waited " + waitedMs + " ms"; }
                @Override public String personSaid() { return "person waited"; }
                @Override public void settle(int status, String received, String type, boolean reached) { settled.incrementAndGet(); }
            };
        }
    }

    static String billedOnce(Duration limit) throws Exception {
        return DriveClient.billed("http://127.0.0.1:9", "stand-in", "{}", limit, () -> "answered", a -> new DriveClient.Sent(200, "{}", "application/json"));
    }

    @Test
    void theCallersWaitEndsAtRoomAtItsTimeLimitAtTenMinutesForAPersonAtHalfAMinuteAndAtAStopOrAnInterruptAsStopped() throws Exception {
        StubHold h = new StubHold();
        DriveClient.HOLD = h;
        // room: it goes on at the give-back itself, after one pause
        TestClock clock = new TestClock();
        DriveClient.CLOCK = clock;
        AtomicReference<Object> got = new AtomicReference<>();
        Thread t = new Thread(() -> { try { got.set(billedOnce(Duration.ofMinutes(5))); } catch (Exception | Error e) { got.set(e); } });
        t.start();
        assertTrue(clock.paused.await(5, TimeUnit.SECONDS), "it waits");
        h.busy.set(false); DriveClient.givenBack();
        t.join(5_000);
        assertEquals("answered", got.get());
        assertEquals(1, clock.pauses.get(), "after one pause, on the give-back itself");
        assertEquals(1, h.settled.get(), "the send it made is settled; the asks that found no room settle nothing");
        // its own time limit: two seconds of the test's clock, asked again every quarter of one
        h.busy.set(true);
        TestClock fwd = new TestClock(); fwd.forward = true; DriveClient.CLOCK = fwd;
        Gated.Refused limit = assertThrows(Gated.Refused.class, () -> billedOnce(Duration.ofSeconds(2)));
        assertEquals("background waited 2000 ms", limit.getMessage(), "it says how long it waited");
        assertEquals(Gated.Refused.WAITED, limit.kind);
        assertEquals(2_000, fwd.now() - 1_000_000, "it waited its own limit and no more");
        // ten minutes for work in the background, whatever its own limit
        TestClock ten = new TestClock(); ten.forward = true; DriveClient.CLOCK = ten;
        assertThrows(Gated.Refused.class, () -> billedOnce(Duration.ofHours(1)));
        assertEquals(DriveClient.WAIT_MOST_MS, ten.now() - 1_000_000);
        // a person who waits on the answer (a chat turn): half a minute, and the person's sentence
        TestClock person = new TestClock(); person.forward = true; DriveClient.CLOCK = person;
        DriveClient.Purse was = DriveClient.useFor(new DriveClient.Purse() {
            @Override public void add(String drive, String m, long p, long c, long w) { }
            @Override public String lane() { return Gated.WAITING; }
        });
        try { assertEquals("person waited", assertThrows(Gated.Refused.class, () -> billedOnce(Duration.ofHours(1))).getMessage()); }
        finally { DriveClient.useFor(was); }
        assertEquals(DriveClient.PERSON_WAIT_MS, person.now() - 1_000_000);
        // a stop of the work ends the wait as stopped
        TestClock stopClock = new TestClock(); DriveClient.CLOCK = stopClock;
        AtomicBoolean stop = new AtomicBoolean();
        Thread s = new Thread(() -> { try { got.set(Stopping.within(stop::get, () -> { try { return billedOnce(Duration.ofMinutes(5)); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new IllegalStateException(e); } })); } catch (RuntimeException e) { got.set(e); } });
        s.start();
        assertTrue(stopClock.paused.await(5, TimeUnit.SECONDS));
        stop.set(true); DriveClient.givenBack();
        s.join(5_000);
        assertInstanceOf(Stopping.Requested.class, got.get(), "a stop reads as stopped, never as a wait that ran out");
        // an interrupt the same
        TestClock intClock = new TestClock(); DriveClient.CLOCK = intClock;
        Thread i = new Thread(() -> { try { got.set(billedOnce(Duration.ofMinutes(5))); } catch (Exception | Error e) { got.set(e); } });
        i.start();
        assertTrue(intClock.paused.await(5, TimeUnit.SECONDS));
        i.interrupt();
        i.join(5_000);
        assertInstanceOf(Stopping.Requested.class, got.get(), "an interrupt reads as stopped: " + got.get());
    }

    @Test
    void aGatesNotNowIsWaitedOutAndAskedAgainByTheCallerTheSameWay() throws Exception {
        TestClock fwd = new TestClock(); fwd.forward = true; DriveClient.CLOCK = fwd;
        AtomicInteger sends = new AtomicInteger();
        String notNow = "{\"" + Gated.MARK + "\":true,\"wait\":true,\"person\":\"" + NodeGates.PERSON_WAITED + "\",\"error\":{\"code\":\"not_now\",\"message\":\"waited\"}}";
        int r = DriveClient.billed("http://127.0.0.1:9", "stand-in", "{}", Duration.ofMinutes(5), sends::incrementAndGet,
                n -> n <= 2 ? new DriveClient.Sent(409, notNow, "application/json") : new DriveClient.Sent(200, "{}", "application/json"));
        assertEquals(3, r, "asked again after each not now, and answered at the third");
        assertEquals(List.of(1_000L, 2_000L), fwd.slept, "a second, then two: a gate is asked again with a back-off, never every quarter second");
        assertEquals(3_000, fwd.now() - 1_000_000);
        for (int k = 1; k <= 5; k++) assertEquals(k == 1 ? 1_000 : k == 2 ? 2_000 : 5_000, DriveClient.gateBackOff(k), "then every five seconds");
        // a gate that keeps saying not now: the wait ends at the call's own limit, with the gate's sentence for it
        Gated.Refused no = assertThrows(Gated.Refused.class, () -> DriveClient.billed("http://127.0.0.1:9", "stand-in", "{}", Duration.ofSeconds(1), () -> 0, n -> new DriveClient.Sent(409, notNow, "application/json")));
        assertEquals("waited", no.getMessage());
        // the gate's own refusal at a cap (402, its mark) is its sentence, said by the caller: never read as the provider's empty account
        DriveClient.HOLD = new DriveClient.Hold() {
            @Override public DriveClient.Room before(String drive, String model, String sent, Duration limit) { return DriveClient.NO_ROOM_NEEDED; }
            @Override public String creditOut(String drive, String model) { return "the provider has no credit"; }
        };
        String capped = "{\"" + Gated.MARK + "\":true,\"error\":{\"code\":\"budget_exceeded\",\"message\":\"This work stopped at its cap\"}}";
        assertEquals(1, DriveClient.billed("http://127.0.0.1:9", "stand-in", "{}", Duration.ofMinutes(5), () -> 1, n -> new DriveClient.Sent(402, capped, "application/json")));
        assertEquals("the provider has no credit", assertThrows(Gated.Refused.class, () -> DriveClient.billed("http://127.0.0.1:9", "stand-in", "{}", Duration.ofMinutes(5), () -> 1,
                n -> new DriveClient.Sent(402, "{\"error\":{\"code\":402,\"message\":\"insufficient credits\"}}", "application/json"))).getMessage(), "the provider's own is");
    }

    // ---- freeing holds ----

    @Test
    void aLiveProcesssHoldIsKeptHoweverOldAnEndedOnesIsFreedAnotherMachinesAfterItsLimitAndWhatWasSpentNever(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        CapsStore mine = Holds.storeOf(store);
        String month = Holds.month();
        mine.seed(CapsStore.ENTRY, "paid", month, 0);
        String[] me = AccountStore.holder().split("\\|", -1);
        assertEquals(5, me.length, "machine, its name, its boot, the process, its start");
        long wall = System.currentTimeMillis(), hour = 60 * 60_000L;
        // a second store on the same file, as another process of the library opens it; its holds then given each holder's name
        try (CapsStore other = CapsStore.open(Holds.fileOf(store))) {
            String live = other.reserve("paid", -1, "", -1, 100_000, month, wall - 2 * hour);   // this process's: alive, its limit long past
            String ended = other.reserve("paid", -1, "", -1, 100_000, month, wall + hour);
            String rebooted = other.reserve("paid", -1, "", -1, 100_000, month, wall + hour);
            String container = other.reserve("paid", -1, "", -1, 100_000, month, wall + hour);
            String away = other.reserve("paid", -1, "", -1, 100_000, month, wall - AccountStore.UNTIL_MARGIN_MS - 60_000);
            String awayNow = other.reserve("paid", -1, "", -1, 100_000, month, wall + hour);
            other.settle(List.of(new CapsStore.Settle(null, "paid", "", month, 70_000, 100_000)));
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + Holds.fileOf(store)); PreparedStatement p = c.prepareStatement("UPDATE holds SET holder = ?, at = ? WHERE id = ?")) {
                Object[][] set = {
                        {live, String.join("|", me), wall - 5 * hour},
                        {ended, me[0] + "|" + me[1] + "|" + me[2] + "|" + me[3] + "|1", wall},          // this machine and boot, its id now another process's
                        {rebooted, me[0] + "|" + me[1] + "|another-boot|" + me[3] + "|" + me[4], wall},   // this machine, started again since: ended
                        {container, me[0] + "|another-name|" + me[2] + "|7|1", wall},                     // a container of the same image: another machine, within its limit
                        {away, "another-machine|its-name|b|7|1", wall},                                   // another machine's: its limit and the margin past
                        {awayNow, "another-machine|its-name|b|7|1", wall}};                               // another machine's, within its limit
                for (Object[] row : set) { p.setString(1, (String) row[1]); p.setLong(2, (Long) row[2]); p.setString(3, (String) row[0]); p.executeUpdate(); }
            }
            assertEquals(AccountStore.Holder.ALIVE, AccountStore.holderState(String.join("|", me)));
            assertEquals(AccountStore.Holder.ENDED, AccountStore.holderState(me[0] + "|" + me[1] + "|another-boot|" + me[3] + "|" + me[4]), "a different boot means ended");
            assertEquals(AccountStore.Holder.UNKNOWN, AccountStore.holderState(me[0] + "|another-name|" + me[2] + "|" + me[3] + "|" + me[4]), "the same machine id under another name: another machine, never read as this one's process");
            assertEquals(AccountStore.Holder.UNKNOWN, AccountStore.holderState("another-machine|its-name|b|7|1"));
            mine.release(mine.reserve("paid", 5_000_000, "", -1, 1_000, month, wall + hour));   // any hold frees what no send holds any more
            List<String> left = new ArrayList<>();
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + Holds.fileOf(store)); Statement st = c.createStatement(); var r = st.executeQuery("SELECT id FROM holds")) { while (r.next()) left.add(r.getString(1)); }
            assertEquals(List.of(live, container, awayNow).stream().sorted().toList(), left.stream().sorted().toList(), "the live process's hold kept however old; the ended ones freed; another machine's kept within its limit");
            assertEquals(70_000, storeSpent("paid"), "and what was spent stays spent");
            assertEquals(300_000, storeHolding("paid"));
        }
        assertEquals(List.of(), Spend.lines(store), "nothing of another process is written anywhere");
    }

    // ---- in a library of one's own, through the drive client ----

    @Test
    void twoCallsAtOnceThatTogetherPassAModelsCapOneStartsAndTheOtherWaitsForIt(@TempDir Path tmp) throws Exception {
        library(tmp);
        TestClock clock = new TestClock();
        DriveClient.CLOCK = clock;
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.45", null);
        long most = helloMost(ModelEntries.get("paid"), 100, url());
        assertTrue(most <= 450_000 && 2 * most > 450_000, "one call's most fits under the cap, two do not: " + most);
        held = 1;
        AtomicReference<Object> a = new AtomicReference<>(), b = new AtomicReference<>();
        Thread ta = new Thread(() -> { try { a.set(new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100)); } catch (RuntimeException e) { a.set(e); } });
        ta.start();
        assertTrue(arrived.await(5, TimeUnit.SECONDS), "the first call is at the model");
        Thread tb = new Thread(() -> { try { b.set(new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100)); } catch (RuntimeException e) { b.set(e); } });
        tb.start();
        assertTrue(clock.paused.await(5, TimeUnit.SECONDS), "the second waits for the first's hold");
        assertEquals(1, calls.get(), "and is not sent meanwhile");
        release.countDown();
        ta.join(5_000); tb.join(5_000);
        assertTrue(a.get() instanceof ObjectNode && b.get() instanceof ObjectNode, a.get() + " / " + b.get());
        assertEquals(2, calls.get());
        assertEquals(1, this.most.get(), "never two at the model at once");
        assertEquals(60_000, storeSpent("paid"), "each counted by the store at what it cost, ten tokens read and ten written: $0.03 each");
        assertEquals(0.06, Spend.monthTotal(store, "paid"), 1e-9, "and the ledger records the same two calls");
        assertEquals(0, storeHolding("paid"), "and nothing is held after");
    }

    @Test
    void aCallWhoseMostWouldPassTheCapIsNotMadeAndAJobsRunStopsKeepingItsWork(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.50", null);
        Spend.record(store, "J-0001", "", e, new long[]{100, 0, 100}, 0.40, 1, "filed", "research");
        long most = helloMost(e, 100, url());
        assertTrue(400_000 + most > 500_000 && 400_000 < 500_000, "below the cap, and not room for one more call: " + most);
        Gated.Refused no = assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100));
        assertEquals(0, calls.get(), "nothing reached the model");
        assertEquals(400_000, storeSpent("paid"), "the store's month began from the ledger's: its seed");
        long refusedMost = Holds.LAST.get().mostMicros();
        assertTrue(400_000 + refusedMost > 500_000, "the call's most, as the hold counted it, would pass the cap: " + refusedMost);
        assertTrue(no.getMessage().startsWith("paid has reached its monthly cap: $0.40 spent of $0.50, and this step could cost up to " + Caps.dollarsUp(refusedMost) + "."), no.getMessage());
        assertTrue(no.getMessage().contains("researchzosho models set paid --cap <dollars>"), no.getMessage());
        // the same call of a job's run: the job is told to stop after it, its work kept; the sentence says how to go on, what it is told if
        // no step of it had run, with what one step could cost, and which cap it was
        List<String> told = new ArrayList<>();
        Holds.CAP_JOB = (job, said) -> { told.add(job + "\n" + said); return true; };
        long[] count = new long[6];
        Holds.runStarts(count, "J-0002", "");
        DriveClient.countInto(count);
        try {
            Gated.Refused run = assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100));
            assertTrue(run.getMessage().startsWith("Stopped at the monthly cap of paid: $0.40 spent of $0.50, and its next step could cost up to "), run.getMessage());
            assertTrue(run.getMessage().endsWith("It kept its work. To go on, raise the cap (researchzosho models set paid --cap <dollars>) or wait until " + Holds.nextMonth() + ", then resume it: researchzosho jobs J-0002 --resume."), run.getMessage());
            String[] lines = told.get(0).split("\n");
            assertEquals("J-0002", lines[0]);
            assertTrue(lines[2].startsWith("Not started: one step of this run could cost up to ") && lines[2].contains("and paid has $0.10 left of its $0.50 cap this month"), lines[2]);
            assertEquals(String.valueOf(Holds.LAST.get().mostMicros()), lines[3], "what the step not made could cost, for its resume");
            assertEquals("entry:paid", lines[4], "and which cap stopped it");
        } finally { DriveClient.stopCounting(); Holds.runEnds(count); }
        // its resume waits until there is room for that step, under the cap that stopped it: the cap raised, it may go on
        assertTrue(Holds.stillAtCap(store, "entry:paid", most).startsWith("paid has spent $0.40 of its $0.50 cap this month, and the run's next step could cost up to "));
        assertNull(Holds.stillAtCap(store, "provider:OpenRouter", most), "a provider's limit is not ours to wait for");
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        assertNull(Holds.stillAtCap(store, "entry:paid", most), "the cap raised: it goes on");
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100);
        assertEquals(1, calls.get(), "and the call is made under the raised cap");
    }

    @Test
    void aFailedCallGivesBackWhatItHeldAndAModelThatCostsNothingHoldsNothing(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.50", null);
        status = 400;
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100));
        assertEquals(1, calls.get());
        assertEquals(0, storeHolding("paid"), "a failed call gives back what it held");
        assertEquals(0, storeSpent("paid"), "and a refused request costs nothing");
        // a model on the person's own machine, with no prices and no cap: no store is opened for it, nothing is put aside
        Path f = Holds.fileOf(store);
        Holds.close(store); deleteStore(f);
        Holds.serve(store);
        ModelEntries.put("house", url(), "a-model-of-ones-own", null, null, null, null);
        status = 200;
        new DriveClient(url(), "a-model-of-ones-own").chat(hello(), M.createArrayNode(), 100);
        assertEquals(2, calls.get());
        assertFalse(Files.exists(f), "a call that costs nothing puts nothing aside");
        // a priced model with no cap, and no store yet: nothing kept either, as before 0.8.5
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, null, null);
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 100);
        assertFalse(Files.exists(f), "no cap, and never one: no store");
    }

    @Test
    void aPhonesCapHoldsForItsWorkAlone(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, null, null);   // no cap of its own: the phone's holds
        Phones.Paired p = Phones.redeem(Phones.pairingCode("pixel", 0.30).code());
        Spend.PHONE.set(p.phone().id());
        try {
            Spend.record(store, "J-0001", "", e, new long[]{100, 0, 100}, 0.10, 1, "filed", "research");
            long most = helloMost(e, 100, url());
            assertTrue(100_000 + most > 300_000, "no room for one more call under the phone's $0.30: " + most);
            Gated.Refused no = assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100));
            assertTrue(no.getMessage().startsWith("The phone pixel has reached its monthly cap: $0.10 spent of $0.30 on paid models, and this step could cost up to "), no.getMessage());
            assertEquals(0, calls.get());
        } finally { Spend.PHONE.remove(); }
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100);
        assertEquals(1, calls.get(), "work that is not the phone's is not held to its cap");
        assertEquals("$0.10", Spend.dollars(Holds.phoneMonthSaid(store, p.phone())), "the phone's month as its cap counts it");
    }

    // ---- every call counted once: metered, outside a job, a run no job registered, a purse already closed ----

    @Test
    void aCallItsStepMetersItselfOutsideAnyJobIsHeldToTheCapAsAPlainCallIs(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.10", null);
        int[] made = new int[2];
        for (int k = 0; k < 2; k++) {
            boolean metered = k == 0;
            String stopped = "";
            for (int i = 0; i < 20; i++) {
                if (metered) DriveClient.meteredByCaller(true);   // a translation's hosted seat, a picture's eyes: the step puts the call on the ledger itself
                try { new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 10); made[k]++; }
                catch (Gated.Refused r) { stopped = r.getMessage(); break; }
                finally { if (metered) DriveClient.meteredByCaller(false); }
            }
            String what = metered ? "metered by its step" : "plain";
            assertTrue(stopped.startsWith("paid has reached its monthly cap"), what + ": " + stopped);
            assertTrue(made[k] >= 1, what);
            assertEquals(30_000L * made[k], storeSpent("paid"), what + ": each counted once by the store");
            assertTrue(storeSpent("paid") <= 100_000 && storeSpent("paid") + Holds.LAST.get().mostMicros() > 100_000, what + ": never past the cap, stopped less than one call's most below it: " + storeSpent("paid"));
            Holds.close(store); deleteStore(Holds.fileOf(store)); Files.deleteIfExists(Spend.file(store)); Holds.serve(store);   // the second kind on a month of its own
        }
        assertEquals(made[0], made[1], "metered or not, the same calls fit");
    }

    @Test
    void aRunNoJobRegisteredAndACallEndingAfterItsPurseClosedAreEachCountedOnce(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        // the nightly explorer's shape: a research run's count, inside a job's purse, that the daemon never registered; its line with job ""
        SpendPurse job = SpendPurse.open(store, SpendPurse.RESEARCH, "J-0200");
        long[] count = new long[6];
        DriveClient.countInto(count);
        for (int i = 0; i < 5; i++) new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 50);
        DriveClient.stopCounting();
        Spend.record(store, "", "I-0001", e, new long[]{count[3], count[4], count[5]}, e.cost(count[3], count[4], count[5]), 60, "filed", "research");
        job.close();
        assertEquals(150_000, storeSpent("paid"), "five calls of $0.03, counted once by the store");
        assertEquals(0.15, Spend.monthTotal(store, "paid"), 1e-9, "and once on the ledger");
        // a call that ends on a pool thread after its work's purse closed (CareerFind hands its purse to its pool)
        SpendPurse p = SpendPurse.open(store, SpendPurse.RESEARCH, "J-0100");
        p.close();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try { pool.submit(() -> { DriveClient.useFor(p); try { return new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 50); } finally { DriveClient.useFor(null); } }).get(5, TimeUnit.SECONDS); }
        finally { pool.shutdownNow(); }
        assertEquals(180_000, storeSpent("paid"), "the late call counted once by the store");
        assertEquals(0.18, Spend.monthTotal(store, "paid"), 1e-9, "and written once on the ledger");
        assertEquals(1, rows(), "one total for the month of paid, and no row a send");
    }

    @Test
    void aSendReAskedAndAStreamThatBreaksAreEachHeldAndCounted(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        // a quick check that came back all thinking is asked again with room: two sends, each held and counted
        bodies.add("{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"let me think\"},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":10,\"total_tokens\":20}}");
        bodies.add("{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"yes\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":10,\"total_tokens\":20}}");
        assertEquals("yes", new DriveClient(url(), "stand-in").classify(hello(), 8));
        assertEquals(2, calls.get(), "asked again");
        assertEquals(1, rows(), "each send settled into its month's total: no row a send");
        assertEquals(60_000, storeSpent("paid"));
        // a stream that breaks in the middle: settled by what was sent and the words that came, never at nothing; then the plain request
        AtomicInteger chats = new AtomicInteger();
        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread server = new Thread(() -> {
                while (!ss.isClosed()) {
                    try (Socket c = ss.accept()) {
                        String req = request(c.getInputStream());
                        OutputStream o = c.getOutputStream();
                        if (req.startsWith("POST") && req.contains("/chat/completions") && chats.incrementAndGet() == 1) {
                            o.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 100000\r\n\r\n"
                                    + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"The harbour's first quay was built of\"}}]}\n\n").getBytes(StandardCharsets.UTF_8));
                            o.flush();
                            continue;   // the connection closes in the middle of the answer
                        }
                        byte[] b = (req.contains("/chat/completions") ? OK : "{\"object\":\"list\",\"data\":[{\"id\":\"stand-in\"}]}").getBytes(StandardCharsets.UTF_8);
                        o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        o.write(b); o.flush();
                    } catch (IOException closed) { if (ss.isClosed()) return; }
                }
            });
            server.setDaemon(true); server.start();
            String streamUrl = "http://127.0.0.1:" + ss.getLocalPort();
            ModelEntries.put("streamed", streamUrl, "streamed-model", "1000/2000", null, "5", null);
            List<String> pieces = new ArrayList<>();
            DriveClient.streamHere(pieces::add);
            ObjectNode got;
            try { got = new DriveClient(streamUrl, "streamed-model").chat(hello(), M.createArrayNode(), 50); }
            finally { DriveClient.streamHere(null); }
            assertEquals("ok", got.path("content").asText(), "the plain request answered after the stream broke");
            assertEquals(2, chats.get(), "two sends");
            assertEquals(2, rows(), "two totals, one for each entry's month, and no hold left");
            long spent = Holds.storeOf(store).entryMonth("streamed", Holds.month()).spent();
            assertTrue(spent > 30_000, "the broken stream counted by its estimate, never at nothing: " + (spent - 30_000) + " for it, beside 30,000 for the plain request");
        }
    }

    /** One request read off a socket: its line and headers, and its body by its length. */
    static String request(InputStream in) throws IOException {
        StringBuilder h = new StringBuilder();
        int c, nl = 0;
        while ((c = in.read()) >= 0) { h.append((char) c); if (c == '\n') { if (++nl == 2) break; } else if (c != '\r') nl = 0; }
        String head = h.toString();
        int len = 0;
        for (String line : head.split("\r\n")) if (line.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(line.substring(15).strip());
        in.readNBytes(len);
        return head;
    }

    // ---- the lock rule ----

    @Test
    void aLedgerLineAndACappedCallAtOnceNeverWaitForEachOtherAndNeverDeadlock(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "50", null);
        CapsStore s = Holds.storeOf(store);
        String month = Holds.month();
        s.seed(CapsStore.ENTRY, "paid", month, 0);
        // a step of the store held (its monitor) while a ledger line is written: the line does not wait for it
        CountDownLatch inStore = new CountDownLatch(1), lineDone = new CountDownLatch(1), let = new CountDownLatch(1);
        Thread step = new Thread(() -> { synchronized (s) { inStore.countDown(); try { let.await(5, TimeUnit.SECONDS); } catch (InterruptedException x) { Thread.currentThread().interrupt(); } } });
        step.start();
        assertTrue(inStore.await(5, TimeUnit.SECONDS));
        Thread line = new Thread(() -> { try { Spend.record(store, "J-1", "", e, new long[]{10, 0, 10}, 0.01, 0, "filed", "research"); Spend.monthTotal(store, "paid"); lineDone.countDown(); } catch (IOException x) { throw new IllegalStateException(x); } });
        line.start();
        assertTrue(lineDone.await(5, TimeUnit.SECONDS), "a ledger line never waits for the store");
        let.countDown(); step.join(5_000);
        // Spend's lock held while a capped call is held and settled: the store never waits for Spend
        CountDownLatch callDone = new CountDownLatch(1);
        synchronized (Spend.class) {
            Thread call = new Thread(() -> { try { String r = s.reserve("paid", 50_000_000, "", -1, 10_000, month, System.currentTimeMillis() + 60_000); s.settle(List.of(new CapsStore.Settle(r, "paid", "", month, 1_000, 10_000))); callDone.countDown(); } catch (IOException x) { throw new IllegalStateException(x); } });
            call.start();
            assertTrue(callDone.await(5, TimeUnit.SECONDS), "a hold and its settling never wait for the ledger's lock");
        }
        // both at once, many times, through the drive client and the ledger: no thread deadlocked
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> all = new ArrayList<>();
        for (int k = 0; k < 2; k++) all.add(pool.submit(() -> { go.await(); for (int i = 0; i < 8; i++) new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20); return null; }));
        for (int k = 0; k < 2; k++) all.add(pool.submit(() -> { go.await(); for (int i = 0; i < 8; i++) { Spend.record(store, "J-2", "", e, new long[]{10, 0, 10}, 0.01, 0, "filed", "research"); Spend.summary(store); } return null; }));
        go.countDown();
        try { for (Future<?> f : all) f.get(10, TimeUnit.SECONDS); }
        finally { assertNull(ManagementFactory.getThreadMXBean().findDeadlockedThreads(), "no thread deadlocked"); pool.shutdownNow(); }
        assertEquals(16, calls.get());
    }

    // ---- one month: the person's own ----

    @Test
    void theMonthIsThePersonsOwnWestAndEastOfGreenwichInTheLedgerTheStoreAndTheSentence(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry west = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        // 23:30 on 30 November in New York is 04:30 on 1 December in Greenwich: the line and the call count in the person's November
        Spend.CLOCK = Clock.fixed(Instant.parse("2026-12-01T04:30:00Z"), ZoneId.of("America/New_York"));
        assertEquals("2026-11", Holds.month());
        Spend.record(store, "J-1", "", west, new long[]{10, 0, 10}, 0.25, 0, "filed", "research");
        assertEquals(0.25, Spend.monthTotal(store, "paid", "2026-11"), 1e-9);
        assertEquals(0, Spend.monthTotal(store, "paid", "2026-12"), 1e-9);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        assertEquals(280_000, Holds.storeOf(store).entryMonth("paid", "2026-11").spent(), "its seed and its call, in November");
        assertEquals(Chrome.now().dayTime("2026-12-01"), Holds.nextMonth(), "and the cap starts again on 1 December");
        // 00:30 on 1 December in Tokyo is 15:30 on 30 November in Greenwich: December
        Spend.CLOCK = Clock.fixed(Instant.parse("2026-11-30T15:30:00Z"), ZoneId.of("Asia/Tokyo"));
        assertEquals("2026-12", Holds.month());
        ModelEntries.Entry east = ModelEntries.put("east", url(), "east-model", "1000/2000", null, "5", null);
        Spend.record(store, "J-2", "", east, new long[]{10, 0, 10}, 0.5, 0, "filed", "research");
        assertEquals(0.5, Spend.monthTotal(store, "east", "2026-12"), 1e-9, "a line read in the person's zone: Tokyo's December");
        assertEquals(0, Spend.monthTotal(store, "east", "2026-11"), 1e-9);
        new DriveClient(url(), "east-model").chat(hello(), M.createArrayNode(), 20);
        assertEquals(530_000, Holds.storeOf(store).entryMonth("east", "2026-12").spent(), "December's seed from December's lines, and its call");
        assertEquals(Chrome.now().dayTime("2027-01-01"), Holds.nextMonth());
    }

    @Test
    void aCallInFlightAtTheMonthsTurnCountsInItsMonthAndHoldsRoomInTheNewOne(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.20", null);
        Spend.CLOCK = Clock.fixed(Instant.parse("2026-11-30T23:59:00Z"), ZoneOffset.UTC);
        held = 1;
        AtomicReference<Object> a = new AtomicReference<>();
        Thread ta = new Thread(() -> { try { a.set(new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20)); } catch (RuntimeException x) { a.set(x); } });
        ta.start();
        assertTrue(arrived.await(5, TimeUnit.SECONDS), "a call of November is at the model");
        Spend.CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:01:00Z"), ZoneOffset.UTC);   // the month turns while it is out
        assertTrue(Holds.storeOf(store).entryMonth("paid", "2026-12").holding() > 0, "its hold is out in December too: room is held for it");
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        release.countDown(); ta.join(5_000);
        assertInstanceOf(ObjectNode.class, a.get());
        assertEquals(30_000, Holds.storeOf(store).entryMonth("paid", "2026-11").spent(), "the call made in November counts in November");
        assertEquals(30_000, Holds.storeOf(store).entryMonth("paid", "2026-12").spent(), "the call made in December, in December");
        assertEquals(0, Holds.storeOf(store).entryMonth("paid", "2026-12").holding());
    }

    // ---- what a person is told before a run starts ----

    @Test
    void beforeARunThePersonIsToldWhatItMayCostWhatIsLeftWhatOneStepMayCostAndWhatHappensAtTheCap(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("dear", url(), "stand-in", "3/15", null, "5", null);
        Spend.record(store, "J-0001", "", e, new long[]{100, 0, 100}, 4.90, 0, "filed", "research");
        ObjectNode told = Holds.beforeRun(store, "dear", false, "");
        String expected = Caps.dollars(Math.round(e.cost(3_000_000, 2_200_000, 70_000) * 1_000_000));
        assertEquals("This run is expected to cost about " + expected + " on dear. Left this month under the cap of dear: $0.10 of $5.00. "
                + "That is more than is left: the run stops when the cap is reached, keeps its work, and can be resumed once the cap is raised or the month turns.", told.path("said").asText());
        assertEquals(told.path("said").asText(), told.path("kept").asText(), "no provider's word: the same for everyone");
        assertTrue(told.path("more_than_left").asBoolean());
        assertEquals(0.10, told.path("caps").get(0).path("left_dollars").asDouble(), 1e-9);
        // less left than one step's least: it will not start, with the two figures
        Spend.record(store, "J-0002", "", e, new long[]{100, 0, 100}, 0.095, 0, "filed", "research");
        long floor = Holds.stepFloor(e);
        assertEquals("This run is expected to cost about " + expected + " on dear. Left this month under the cap of dear: $0.00 of $5.00. One step of it can cost up to " + Caps.dollarsUp(floor)
                + ", and $0.00 is left under the cap of dear: it will not start until the cap is raised or the month turns.", Holds.beforeRun(store, "dear", false, "").path("said").asText());
        // more left than that, less than the most a step of it held this month: it may stop at its first paid step
        ModelEntries.put("dear", url(), "stand-in", "3/15", null, "5.03", null);
        Holds.storeOf(store).seed(CapsStore.ENTRY, "dear", Holds.month(), micros(4.995));
        Holds.storeOf(store).settle(List.of(new CapsStore.Settle(null, "dear", "", Holds.month(), 0, 50_000)));   // a step of it held $0.05 this month
        String first = Holds.beforeRun(store, "dear", false, "").path("said").asText();
        assertTrue(first.endsWith("One step of it can cost up to $0.05, and $0.03 is left under the cap of dear: it may stop at its first paid step."), first);
        ModelEntries.put("dear", url(), "stand-in", "3/15", null, "500", null);
        assertFalse(Holds.beforeRun(store, "dear", false, "").path("more_than_left").asBoolean(), "within what is left: nothing said of a stop");
        ModelEntries.put("house", url(), "stand-in", null, null, null, null);
        Config.set(DriveClient.hostKeySetting("127.0.0.1"), "");
        assertNull(Holds.beforeRun(store, "house", false, ""), "a model that costs nothing says nothing of money");
        // the same sentence in the protocol's answer, and on the job's record for every surface to show
        Config.set(DriveClient.hostKeySetting("127.0.0.1"), "made-up-test-key");
        ObjectNode r = new LibraryProtocol(store).research(M.createObjectNode().put("question", "When was the harbour's first quay built, and by whom?").put("model", "dear"));
        assertTrue(r.path("cost").path("said").asText().startsWith("This run is expected to cost about "), r.toString());
        assertEquals(r.path("cost").path("said").asText(), Jobs.view(new Jobs(store, x -> "").get(r.path("job_id").asText())).path("cost_said").asText());
        // under a service the same rules, the account's: what is left rounded down, and one step's least against it
        assertEquals("This run is expected to cost about $0.50 on dear. Left this month: $0.00 of $5.00. One step of it can cost up to " + Caps.dollarsUp(floor) + ", and $0.00 is left under the cap of this account: it will not start until the cap is raised or the month turns.",
                CapsSpending.beforeSaid(500_000, "dear", 5_000_000, 9_000, -1));
        assertEquals("This run is expected to cost about $1.50 on dear. Left this month: $0.99 of $5.00. That is more than is left: the run stops when the cap is reached, keeps its work, and can be resumed once the cap is raised or the month turns.",
                CapsSpending.beforeSaid(1_500_000, "dear", 5_000_000, 999_999, -1), "what is left rounded down: $0.999999 reads $0.99");
    }

    // ---- the ledger, on its own ----

    @Test
    void aStopAndItsResumeWriteEachCallOnceAtThePriceItWasMadeAtAndCountAsOneRun(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "100/200/10", null, null, null);   // a cache read at a tenth of the price
        String cachedAnswer = "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10000,\"prompt_tokens_details\":{\"cached_tokens\":9000},\"completion_tokens\":10,\"total_tokens\":10010}}";
        double one = e.cost(10_000, 9_000, 10);
        // the first run: two calls, most of each read from the cache; it stops at a cap and writes its line
        Researcher first = new Researcher(Researcher.drive(url(), "stand-in"), new ResearcherTest.FakeTools(), s -> { }, 1);
        first.entry(e);
        DriveClient.countInto(first.usage);
        bodies.add(cachedAnswer); bodies.add(cachedAnswer);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        DriveClient.stopCounting();
        Spend.record(store, "J-0007", "", e, first.fresh(), first.freshCost(), 0, Jobs.CAPPED, "research");
        assertEquals(2 * one, Spend.monthTotal(store, "paid"), 1e-9);
        // taken up again: its two kept calls given back (prompt and completion alone, as the record keeps them), and one call made now
        Researcher again = new Researcher(Researcher.drive(url(), "stand-in"), new ResearcherTest.FakeTools(), s -> { }, 1);
        again.entry(e);
        again.spentBefore(Spend.jobCost(store, "J-0007", "paid", "research"));
        DriveClient.countInto(again.usage);
        DriveClient.countReplayed(new long[]{10_000, 10}); DriveClient.countReplayed(new long[]{10_000, 10});
        bodies.add(cachedAnswer);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        DriveClient.stopCounting();
        assertEquals(30_000, again.usage()[0], "the run's count holds every call, the given back among them");
        assertEquals(10_000, again.fresh()[0], "its own: the one call made now");
        Spend.record(store, "J-0007", "I-0001", e, again.fresh(), again.freshCost(), 90, "filed", "research");
        assertEquals(3 * one, Spend.monthTotal(store, "paid"), 1e-9, "each call once, at the price it was made at: nothing phantom from the replay");
        assertEquals(3 * one, again.wholeCost(), 1e-9, "and the report says the whole");
        assertTrue(again.cost() > 3 * one, "where the count with the given-back calls priced without their cache would say more: " + again.cost());
        // the summary counts a stop and its resume as one run, and the average takes them together
        JsonNode row = Spend.summary(store).path("entries").get(0);
        assertEquals(1, row.path("runs_all").asInt(), row.toString());
        assertEquals(1, row.path("runs_month").asInt());
        Spend.record(store, "J-0008", "I-0002", e, new long[]{10, 0, 10}, 0.0, 30, "filed", "research");
        Spend.record(store, "J-0009", "I-0003", e, new long[]{10, 0, 10}, 0.0, 60, "filed", "research");
        double[] avg = Spend.average(store, "stand-in", "research");
        assertEquals(3, avg[2], 1e-9, "three runs, not four lines");
        assertEquals((90 + 30 + 60) / 3.0 / 60.0, avg[0], 1e-9);
        assertEquals(3 * one / 3, avg[1], 1e-9, "the resumed run's cost is its two lines'");
    }

    @Test
    void aCappedEntrysMonthIsTheCapsOwnFigureAndWhatTheLinesDoNotHoldYetIsSaidApart(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, null, null);
        SpendPurse running = SpendPurse.open(store, SpendPurse.RESEARCH, "J-0300");   // work still running: its calls are on no line yet
        bodies.add("{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":7,\"total_tokens\":17}}");
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);   // $0.024: the cap counts $0.03 of it, rounded up as its sentences round it
        JsonNode paid = row("paid");
        assertEquals(0.0, paid.path("month").asDouble(), 1e-9, "the month's column is the lines', as before");
        assertEquals(0.03, paid.path("cap_counted").asDouble(), 1e-9, "beside the cap, what it counts against it, rounded up");
        assertEquals(0.02, paid.path("unlisted_month").asDouble(), 1e-9);
        String said = Spend.rowSaid(paid, Chrome.ENGLISH);
        assertTrue(said.contains("$0.02 of this month is not in the runs and calls counted here yet: work still running, or work that was stopped before it finished"), said);
        assertTrue(said.endsWith("cap $5.00 a month, $0.03 counted against it"), said);
        running.close();
        paid = row("paid");
        assertFalse(paid.has("unlisted_month"), "on its line now: " + paid);
        assertEquals(0.02, paid.path("month").asDouble(), 1e-9);
        assertEquals(0.03, paid.path("cap_counted").asDouble(), 1e-9);
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
        JsonNode open = row("open");
        assertEquals(0.03, open.path("month").asDouble(), 1e-9, "an entry with no cap reads its lines, as before");
        assertFalse(open.has("unlisted_month") || open.has("cap_counted"));
    }

    JsonNode row(String entry) {
        for (JsonNode r : Spend.summary(store).path("entries")) if (r.path("name").asText().equals(entry)) return r;
        throw new AssertionError("no row for " + entry + ": " + Spend.summary(store));
    }

    // ---- what the provider says is left on the key, and a provider that runs out of credit ----

    /** A made-up answer of OpenRouter's key address, in its shape: no real key, label or account. */
    static OutsideServices.Res keyAnswer(String limit, String remaining) {
        return new OutsideServices.Res(200, Map.of(), "{\"data\":{\"label\":\"test key\",\"usage\":1.25,\"limit\":" + limit + ",\"limit_remaining\":" + remaining + ",\"is_free_tier\":false}}");
    }

    @Test
    void beforeARunOnOpenRouterWhatTheProviderSaysIsLeftIsToldTheOwnerAloneTheNearestLimitFirst(@TempDir Path tmp) throws Exception {
        library(tmp);
        String drive = "https://openrouter.ai/api/v1";
        Config.set(DriveClient.hostKeySetting("openrouter.ai"), "made-up-router-key");
        after.add(() -> { try { Config.set(DriveClient.hostKeySetting("openrouter.ai"), ""); } catch (IOException e) { throw new IllegalStateException(e); } });
        ModelEntries.Entry e = ModelEntries.put("router", drive, "made-up/model", "3/15", null, "50", null);
        String expected = Caps.dollars(Math.round(e.cost(3_000_000, 2_200_000, 70_000) * 1_000_000));
        List<String> asked = new ArrayList<>();
        AtomicReference<OutsideServices.Res> answer = new AtomicReference<>(keyAnswer("10", "8.75"));
        assertEquals(ProviderLeft.OFF, ProviderLeft.WAIT, "every test process starts with the provider not asked (researchzosho.provider_left=off)");
        assertNull(ProviderLeft.of(e), "so a test that names an OpenRouter model reaches no one");
        ProviderLeft.WAIT = ProviderLeft.THREAD;   // this test asks: of the stand-in below, never of openrouter.ai
        OutsideServices.HTTP = r -> { asked.add(r.method() + " " + r.url() + " " + r.headers()); return answer.get(); };
        AtomicLong at = new AtomicLong(1_000_000);
        ProviderLeft.NOW = at::get;
        assertFalse(Holds.beforeRun(store, "router", false, "", false).path("said").asText().contains("OpenRouter"), "anyone but the owner: the provider is not asked");
        assertEquals(List.of(), asked);
        ObjectNode owners = Holds.beforeRun(store, "router", false, "", true);
        assertEquals("This run is expected to cost about " + expected + " on router. OpenRouter says $8.75 is left on this key, of its limit of $10.00. Left this month under the cap of router: $50.00 of $50.00. "
                + "That is more than is left on the key: the run stops when the account runs out, keeps its work, and can be resumed after a top-up.", owners.path("said").asText(), "the nearer limit first, and what happens there");
        assertFalse(owners.path("kept").asText().contains("OpenRouter"), "what the job keeps has no word of the key");
        ObjectNode readers = Holds.forReaders(owners);
        assertEquals(owners.path("kept").asText(), readers.path("said").asText());
        for (JsonNode c : readers.path("caps")) assertFalse("provider".equals(c.path("cap").asText()), "and no figure of the key: " + readers);
        assertEquals(List.of("GET https://openrouter.ai/api/v1/auth/key {Authorization=Bearer made-up-router-key}"), asked, "one question, with the run's own key, to the provider's own key address and no other");
        Holds.beforeRun(store, "router", false, "", true);
        assertEquals(1, asked.size(), "kept a few minutes: a run of starts asks once");
        // the owner's start in the protocol (the terminal names no one): the answer says it, the job keeps the sentence without it
        ObjectNode r = new LibraryProtocol(store).research(M.createObjectNode().put("question", "Who built the harbour's first quay?").put("model", "router"));
        assertTrue(r.path("cost").path("said").asText().contains("OpenRouter says $8.75"), r.toString());
        assertFalse(Jobs.view(new Jobs(store, x -> "").get(r.path("job_id").asText())).path("cost_said").asText().contains("OpenRouter"));
        // our cap the nearer one: named first, and its own sentence said
        at.addAndGet(ProviderLeft.KEEP_MS);
        answer.set(keyAnswer("100", "90"));
        ModelEntries.put("router", drive, "made-up/model", "3/15", null, "9", null);
        assertEquals("This run is expected to cost about " + expected + " on router. Left this month under the cap of router: $9.00 of $9.00. OpenRouter says $90.00 is left on this key, of its limit of $100.00. "
                + "That is more than is left: the run stops when the cap is reached, keeps its work, and can be resumed once the cap is raised or the month turns.", Holds.beforeRun(store, "router", false, "", true).path("said").asText());
        // a key with no limit set says nothing of what is left: nothing is said of it
        at.addAndGet(ProviderLeft.KEEP_MS);
        answer.set(keyAnswer("null", "null"));
        ModelEntries.put("router", drive, "made-up/model", "3/15", null, "50", null);
        String none = Holds.beforeRun(store, "router", false, "", true).path("said").asText();
        assertFalse(none.contains("OpenRouter") || none.contains("$0.00"), none);
        // a provider that refuses, or is slower than the start waits: the line is left out, and the start goes on at the bound
        at.addAndGet(ProviderLeft.KEEP_MS);
        answer.set(new OutsideServices.Res(401, Map.of(), "{\"error\":{\"message\":\"no\"}}"));
        assertFalse(Holds.beforeRun(store, "router", false, "", true).path("said").asText().contains("OpenRouter"));
        at.addAndGet(ProviderLeft.KEEP_MS);
        CountDownLatch never = new CountDownLatch(1);
        OutsideServices.HTTP = q -> { try { never.await(5, TimeUnit.SECONDS); } catch (InterruptedException x) { Thread.currentThread().interrupt(); } return keyAnswer("10", "8.75"); };
        AtomicLong waited = new AtomicLong();
        ProviderLeft.WAIT = (ask, ms) -> { Future<OutsideServices.Res> f = Executors.newSingleThreadExecutor().submit(ask); waited.set(ms); at.addAndGet(ms); if (!f.isDone()) { f.cancel(true); throw new TimeoutException(); } return f.get(); };
        String slow = Holds.beforeRun(store, "router", false, "", true).path("said").asText();
        assertFalse(slow.contains("OpenRouter"), slow);
        assertEquals(ProviderLeft.WAIT_MS, waited.get(), "the start waited the bound of its own, no more, and went on");
        never.countDown();
    }

    @Test
    void noCreditIsReadByStatusAndCodeInEachProvidersShapeAndARateLimitIsNot() {
        // made up by hand in each provider's shape, from its error page as read on 2026-11-28
        assertTrue(DriveClient.noCredit(402, "{\"error\":{\"code\":402,\"message\":\"Your account or API key has insufficient credits.\"}}"), "OpenRouter");
        assertTrue(DriveClient.noCredit(400, "{\"error\":{\"code\":\"payment_required\",\"message\":\"no\"}}"), "OpenRouter's typed code");
        assertTrue(DriveClient.noCredit(402, "{\"error\":{\"message\":\"Insufficient Balance\",\"type\":\"unknown_error\"}}"), "DeepSeek");
        assertTrue(DriveClient.noCredit(402, "{\"type\":\"error\",\"error\":{\"type\":\"billing_error\",\"message\":\"There's an issue with your billing or payment information.\"}}"), "Anthropic");
        assertTrue(DriveClient.noCredit(429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"enforced_spend_limit_reached: the workspace's spend limit\"}}"), "Anthropic's spend limit, as its client reads it");
        assertTrue(DriveClient.noCredit(429, "{\"error\":{\"message\":\"Your organization has no prepaid credits remaining.\",\"type\":\"insufficient_quota\",\"code\":\"credit_balance_exhausted\"}}"), "OpenAI");
        assertTrue(DriveClient.noCredit(429, "{\"error\":{\"message\":\"quota\",\"type\":\"insufficient_quota\",\"code\":null}}"), "OpenAI's older type");
        assertTrue(DriveClient.noCredit(402, "{\"error\":{\"code\":402,\"status\":\"PAYMENT_REQUIRED\",\"message\":\"depleted\"}}"), "Gemini");
        assertTrue(DriveClient.noCredit(400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Your credit balance is too low to access the Anthropic API.\"}}"), "Anthropic's 400, from memory");
        assertFalse(DriveClient.noCredit(400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"max_tokens: too large\"}}"), "Anthropic's other 400s");
        assertFalse(DriveClient.noCredit(429, "{\"error\":{\"code\":429,\"message\":\"You exceeded your current quota, please check your plan and billing details.\",\"status\":\"RESOURCE_EXHAUSTED\"}}"), "Gemini's rate limit, words of billing and all");
        assertFalse(DriveClient.noCredit(429, "{\"error\":{\"message\":\"Rate limit reached for requests\",\"type\":\"requests\",\"code\":\"rate_limit_exceeded\"}}"), "OpenAI's rate limit");
        assertFalse(DriveClient.noCredit(429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Number of request tokens has exceeded your per-minute rate limit\"}}"), "Anthropic's rate limit");
        assertFalse(DriveClient.noCredit(429, "{\"error\":{\"code\":429,\"message\":\"Rate limit exceeded: free-models-per-day\",\"metadata\":{}}}"), "OpenRouter's rate limit");
        assertFalse(DriveClient.noCredit(500, "billing quota credit"), "never loose words");
    }

    @Test
    void aProviderThatRunsOutOfCreditInTheMiddleStopsTheRunWithItsWorkKeptAndTheResumedRunRepeatsNoPaidCall(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1/2", null, null, null);
        failAfter = 1;   // the provider answers the first call, then has no credit
        AtomicInteger firstCalls = new AtomicInteger();
        Jobs jobs = new Jobs(store, (j, d) -> {
            String id = j.path("job_id").asText();
            long[] count = new long[6];
            Holds.runStarts(count, id, ""); DriveClient.countInto(count);
            try (Checkpoint cp = Checkpoint.open(store, id, "research", "b")) {
                DriveClient c = new DriveClient(url(), "stand-in");
                if (cp.get("step1") == null) { cp.put("step1", M.getNodeFactory().textNode(c.chat(hello(), null, 20).path("content").asText())); firstCalls.incrementAndGet(); }
                cp.position(M.createObjectNode().put("turn", 1), "turn 1");
                return "done: " + cp.get("step1").asText() + " then " + c.chat(hello(), null, 20).path("content").asText();
            } finally { DriveClient.stopCounting(); Holds.runEnds(count); }
        }, List.of(url()), 1);
        Predicate<String> probe = Jobs.PROBE;
        Jobs.PROBE = d -> true;   // the model is taken as answering: no look at it counts as one of its calls
        after.add(() -> Jobs.PROBE = probe);
        Holds.CAP_JOB = jobs::capJob; Checkpoint.CAPPED = jobs::isCapped;
        LinkedBlockingQueue<String> ended = new LinkedBlockingQueue<>();
        Jobs.ENDED = ended::add;
        jobs.start();
        try {
            String id = jobs.submit("research", "person", M.createObjectNode().put("question", "How were the gears cut?"));
            assertEquals(id, ended.poll(10, TimeUnit.SECONDS));
            ObjectNode capped = jobs.get(id);
            assertEquals(Jobs.CAPPED, capped.path("state").asText(), capped.toString());
            assertEquals("Stopped: 127.0.0.1 says the account has no credit left. It kept its work. To go on, top up the account, then resume it: researchzosho jobs " + id + " --resume.", capped.path("waiting").asText());
            assertEquals("provider:127.0.0.1", capped.path("cap_of").asText(), "which limit stopped it: the provider's, nothing of ours to wait for");
            assertEquals("Stopped by its cap at turn 1; it resumes from there.", Jobs.view(capped).path("resumed").asText(), "its work is kept, to the turn it reached");
            assertEquals(2, calls.get(), "the call the provider refused was its second; nothing more was asked");
            failAfter = -1;   // topped up
            assertTrue(jobs.resumeCapped(id));
            jobs.pickUp();
            assertEquals(id, ended.poll(10, TimeUnit.SECONDS));
            ObjectNode done = jobs.get(id);
            assertEquals("done", done.path("state").asText(), done.toString());
            assertEquals("done: ok then ok", done.path("result").asText());
            assertEquals(1, firstCalls.get(), "the paid call it had made was given back from its kept work, not made again");
            assertEquals(3, calls.get(), "one more call: the one the provider had refused");
        } finally { jobs.stop(); }
    }

    @Test
    void aJobACapStoppedResumesUnderThatCapAndOneThatKeptStepsWithNoPositionWaitsToResume(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, null, null);
        ModelEntries.Entry probeEyes = ModelEntries.put("eyes", url(), "eyes-model", "1000/2000", null, "5", null);
        long eyesMost = helloMost(probeEyes, 20, url());
        String cap = String.valueOf((eyesMost + 15_000) / 1e6);   // room for one of the step's calls on that model, not for two
        ModelEntries.put("eyes", url(), "eyes-model", "1000/2000", null, cap, null);   // the cap of another model a step uses, not the run's own
        Jobs jobs = new Jobs(store, (j, d) -> {
            String id = j.path("job_id").asText();
            long[] count = new long[6];
            Holds.runStarts(count, id, ""); DriveClient.countInto(count);
            try (Checkpoint cp = Checkpoint.open(store, id, Seeks.KIND_MERGE, "b")) {
                // a merge's shape: its steps kept, no position said
                if (cp.get("step1") == null) cp.put("step1", M.getNodeFactory().textNode(new DriveClient(url(), "stand-in").chat(hello(), null, 20).path("content").asText()));
                new DriveClient(url(), "eyes-model").chat(hello(), null, 20);
                new DriveClient(url(), "eyes-model").chat(hello(), null, 20);
                return "done";
            } finally { DriveClient.stopCounting(); Holds.runEnds(count); }
        }, List.of(url()), 1);
        Predicate<String> probe = Jobs.PROBE;
        Jobs.PROBE = d -> true;
        after.add(() -> Jobs.PROBE = probe);
        Holds.CAP_JOB = jobs::capJob; Checkpoint.CAPPED = jobs::isCapped;
        LinkedBlockingQueue<String> ended = new LinkedBlockingQueue<>();
        Jobs.ENDED = ended::add;
        jobs.start();
        try {
            String id = jobs.submit(Seeks.KIND_MERGE, "person", M.createObjectNode().put("question", "Merge the seeks"));
            assertEquals(id, ended.poll(10, TimeUnit.SECONDS));
            ObjectNode capped = jobs.get(id);
            assertEquals(Jobs.CAPPED, capped.path("state").asText(), "it kept a step: it waits to resume, never 'Not started': " + capped);
            assertEquals("entry:eyes", capped.path("cap_of").asText(), "the cap that stopped it: the step's model's, not the run's own");
            Exception no = assertThrows(Exception.class, () -> jobs.resumeCapped(id), "no room yet under the cap that stopped it");
            assertTrue(no.getMessage().startsWith("eyes has spent $0.03 of its "), no.getMessage());
            ModelEntries.put("eyes", url(), "eyes-model", "1000/2000", null, "5", null);
            assertTrue(jobs.resumeCapped(id), "that cap raised: it resumes");
            jobs.pickUp();
            assertEquals(id, ended.poll(10, TimeUnit.SECONDS));
            assertEquals("done", jobs.get(id).path("state").asText(), jobs.get(id).toString());
        } finally { jobs.stop(); }
    }

    // ---- a translation's line, the night's word, a damaged store, a store of 0.8.4, a key sent on ----

    @Test
    void aTranslationThatEndsWithoutFinishingWritesWhatItSpentAndItsResumeOnlyItsOwnCalls(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("router", "https://openrouter.ai/api/v1", "made-up/model", "1/2", null, null, null);   // hosted: a seat that writes its own line
        long[] seat = {1_000, 100, 0, 1_000, 100, 0};   // a seat's count: read, written, cached; then the same of this run's own calls
        Translation.Seats seats = new Translation.Seats(null, "made-up/model", "router", e, null, "made-up/model", "router", e, true, false, "", seat, new long[6], "");
        Translation.tally(store, "J-0009", seats, 0, "failed");   // what runJob's end writes when the translation does not finish
        assertEquals(e.cost(1_000, 0, 100), Spend.monthTotal(store, "router"), 1e-9, "what it spent is on the ledger at once");
        // taken up again in a new process: its count holds the calls given back from its kept work, its own count only the new ones
        long[] again = {3_000, 300, 0, 2_000, 200, 0};
        Translation.Seats resumed = new Translation.Seats(null, "made-up/model", "router", e, null, "made-up/model", "router", e, true, false, "", again, new long[6], "");
        ObjectNode spent = Translation.tally(store, "J-0009", resumed, 40, "filed");
        assertEquals(e.cost(3_000, 0, 300), Spend.monthTotal(store, "router"), 1e-9, "the whole translation, each call once");
        assertEquals(2_000, Spend.lines(store).get(1).path("prompt").asLong(), "its last line holds what it read after it was taken up");
        assertEquals("failed", Spend.lines(store).get(0).path("status").asText());
        assertEquals(e.cost(3_000, 0, 300), spent.path("translator_dollars").asDouble(), 0.005, "the job's record keeps the whole");
        assertEquals(1, Spend.summary(store).path("entries").get(0).path("runs_all").asInt(), "one run");
    }

    @Test
    void aTranslationStoppedInTheMiddleWritesWhatItsHostedSeatSpent(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("router", "https://openrouter.ai/api/v1", "stand-in", "1/2", null, null, null);
        Config.set(DriveClient.hostKeySetting("openrouter.ai"), "made-up-router-key");   // the seat is a stand-in: nothing is sent to that host
        after.add(() -> { try { Config.set(DriveClient.hostKeySetting("openrouter.ai"), ""); } catch (IOException x) { throw new IllegalStateException(x); } });
        TranslationTest.Script sc = DocNamesTest.script();
        long[] usage = new long[3];
        AtomicInteger units = new AtomicInteger();
        UnaryOperator<String> translate = sc.translate;
        sc.translate = t -> {   // each unit's call counted on the seat, as a hosted seat's server reports it; the second is never answered
            if (units.incrementAndGet() > 1) throw new IllegalStateException("drive HTTP 500: the server went away");
            synchronized (usage) { usage[0] += 1_000; usage[1] += 100; }
            return translate.apply(t);
        };
        Researcher.Drive d = TranslationTest.standIn(sc, "stand-in");
        Translation.SeatMaker seats = Translation.SEATS;
        Predicate<String> answers = Translation.DRIVE_ANSWERS;
        after.add(() -> { Translation.SEATS = seats; Translation.DRIVE_ANSWERS = answers; });
        Translation.SEATS = (drive, model, judge, back) -> new Translation.Seats(d, "stand-in", "router", e, d, "stand-in", "router", e, true, false, "", usage, new long[3], "");
        Translation.DRIVE_ANSWERS = u -> true;
        Path in = DocNamesTest.doc(tmp.resolve("docs"));
        ObjectNode job = M.createObjectNode().put("job_id", "J-0011");
        ObjectNode args = Translation.args(in, in.getFileName().toString(), "en", "", "checked", tmp.resolve("out").resolve("doc.en.md"), null, "cli");
        args.put("model_entry", "router");
        job.set("args", args);
        RuntimeException ended = assertThrows(RuntimeException.class, () -> Translation.runJob(store, job, "http://127.0.0.1:1", "stand-in", p -> { }, () -> false, Checkpoint.NONE));
        List<JsonNode> lines = Spend.lines(store).stream().filter(l -> "J-0011".equals(l.path("job").asText())).toList();
        assertEquals(1, lines.size(), "the translation that did not finish wrote its line: " + Spend.lines(store) + " / it ended: " + ended + " / its seat read " + usage[0] + " in " + units.get() + " units");
        assertEquals("translate", lines.get(0).path("kind").asText());
        assertEquals("failed", lines.get(0).path("status").asText());
        assertEquals(usage[0], lines.get(0).path("prompt").asLong(), "what its seat had read before it ended");
        assertEquals(e.cost(usage[0], 0, usage[1]), Spend.monthTotal(store, "router"), 1e-4);
    }

    @Test
    void aNightsStepsStoppedByRealRefusalsAreSaidAsWhatStoppedThemUntilANightRunsWhole(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry capped = ModelEntries.put("capped", url(), "capped-model", "1000/2000", null, "0.50", null);
        ModelEntries.put("credit", url(), "credit-model", "1000/2000", null, null, null);
        Spend.record(store, "J-0001", "", capped, new long[]{100, 0, 100}, 0.45, 1, "filed", "research");
        List<Crews.Step> night = new ArrayList<>();
        night.add(Crews.step(store, "subjects", () -> "classed 3"));
        // a cap: the store's own no
        night.add(Crews.step(store, "claims", () -> new DriveClient(url(), "capped-model").chat(hello(), M.createArrayNode(), 100).toString()));
        // the provider's credit: its 402
        failAfter = calls.get();
        night.add(Crews.step(store, "reading", () -> new DriveClient(url(), "credit-model").chat(hello(), M.createArrayNode(), 100).toString()));
        failAfter = -1;
        // a wait for room that ran out: another send of the same entry holds what is left
        long most = helloMost(ModelEntries.get("credit"), 20, url());
        ModelEntries.put("busy", url(), "busy-model", "1000/2000", null, String.valueOf((most + most / 2) / 1e6), null);
        held = calls.get() + 1;
        DriveClient.WAIT_MOST_MS = 2_000;   // its bound, on the test's clock
        Thread out = new Thread(() -> new DriveClient(url(), "busy-model").chat(hello(), M.createArrayNode(), 20));
        out.start();
        long t0 = System.nanoTime();
        while (now.get() < 1 && System.nanoTime() - t0 < 5_000_000_000L) Thread.onSpinWait();   // the other send is at the model, its hold out
        assertEquals(1, now.get());
        night.add(Crews.step(store, "bridges", () -> new DriveClient(url(), "busy-model").chat(hello(), M.createArrayNode(), 20).toString()));
        release.countDown(); out.join(5_000);
        // a node's gate's own no
        night.add(Crews.step(store, "sources", () -> { Gated.throwIfRefused(403, "{\"" + Gated.MARK + "\":true,\"error\":{\"code\":\"forbidden\",\"message\":\"This call is no use's.\"}}"); return "ok"; }));
        // the caps' store that could not be asked: a file this user may not open
        Path f = Holds.fileOf(store);
        Holds.close(store);
        assertTrue(OnDisk.file(f).setReadable(false, false) && OnDisk.file(f).setWritable(false, false));
        after.add(() -> { OnDisk.file(f).setReadable(true, false); OnDisk.file(f).setWritable(true, false); });
        Holds.serve(store);
        assumeFalse(Files.isReadable(f), "a process that reads every file (root) cannot be kept from it");
        night.add(Crews.step(store, "dna", () -> new DriveClient(url(), "capped-model").chat(hello(), M.createArrayNode(), 1).toString()));
        OnDisk.file(f).setReadable(true, false); OnDisk.file(f).setWritable(true, false);
        for (Crews.Step st : night) assertTrue(st.name().equals("subjects") || st.outcome().startsWith(Crews.NOT_DONE), st.toString());
        Crews.nightEnded(store, night, true);
        String day = Chrome.now().day(LocalDate.now().toString()), said = Crews.cappedSaid(store);
        assertTrue(said.startsWith("The nightly work of " + day + " was not all done: claims stopped at a cap. capped has reached its monthly cap: $0.45 spent of $0.50"), said);
        assertTrue(said.contains("The nightly work of " + day + " was not all done: reading stopped because the model's provider has no credit left. 127.0.0.1 says the account has no credit left, so this step was not made."), said);
        assertTrue(said.contains("The nightly work of " + day + " was not all done: bridges waited for room under a cap and was not made. This step waited 2 seconds"), said);
        assertTrue(said.contains("The nightly work of " + day + " was not all done: the service refused sources. This call is no use's."), said);
        assertTrue(said.contains("The nightly work of " + day + " was not all done: dna stopped because the library could not check its spending caps. " + Holds.STORE_REFUSED), said);
        Crews.nightEnded(store, List.of(new Crews.Step("subjects", "classed 1", 5)), false);
        assertFalse(Crews.cappedSaid(store).isEmpty(), "a night stopped before its end leaves the word as it was");
        Crews.nightEnded(store, List.of(new Crews.Step("subjects", "classed 1", 5), new Crews.Step("claims", "2 read", 5)), true);
        assertEquals("", Crews.cappedSaid(store), "gone once a night runs whole");
    }

    @Test
    void aStoreThatIsNotAStoreIsSetAsideABusyOneIsNotAndAProcessFindsTheNewFileAtItsNextCall(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        Path f = Holds.fileOf(store);
        Files.createDirectories(f.getParent());
        // garbage bytes: a copy torn in a write, a disk that filled
        Files.writeString(f, "these bytes are not a store of any kind\n".repeat(200));
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100);
        assertEquals(1, calls.get(), "the call goes on");
        long aside;
        try (var l = Files.list(f.getParent())) { aside = l.filter(p -> p.getFileName().toString().startsWith(Holds.FILE + ".unreadable-")).count(); }
        assertEquals(1, aside, "the unreadable store is set aside under a dated name");
        assertEquals(0, storeHolding("paid"), "and a new one answers");
        // how a damaged store is told from a busy one: by SQLite's own codes, read off real errors
        SQLException damaged = null;
        Path garbage = tmp.resolve("garbage.db");
        Files.writeString(garbage, "not a store\n".repeat(400));
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + garbage); Statement st = c.createStatement()) { st.execute("SELECT 1 FROM reserved"); }
        catch (SQLException x) { damaged = x; }
        assertTrue(Holds.unreadable(damaged), "not a store: set aside: " + damaged);
        SQLException busy = null;
        Properties noWait = new Properties();
        noWait.setProperty("busy_timeout", "0");
        try (Connection a = DriverManager.getConnection("jdbc:sqlite:" + f); Statement sa = a.createStatement()) {
            sa.execute("BEGIN IMMEDIATE");
            try (Connection b = DriverManager.getConnection("jdbc:sqlite:" + f, noWait); Statement sb = b.createStatement()) { sb.execute("BEGIN IMMEDIATE"); }
            catch (SQLException x) { busy = x; }
            sa.execute("ROLLBACK");
        }
        assertFalse(Holds.unreadable(busy), "another process writing it: waited for, never set aside: " + busy);
        assertTrue(busy != null && String.valueOf(busy.getMessage()).contains("SQLITE_BUSY"), "and that is what SQLite says of it: " + busy);
        // another process set the file aside and made it again: this one opens the new file at its next call
        CapsStore before = Holds.storeOf(store);
        Files.move(f, tmp.resolve("moved.db"));
        for (String end : List.of("-wal", "-shm")) Files.deleteIfExists(f.resolveSibling(f.getFileName() + end));
        try (CapsStore made = CapsStore.open(f)) { made.seed(CapsStore.ENTRY, "paid", Holds.month(), 1_230_000); }
        CapsStore after = Holds.storeOf(store);
        assertNotSame(before, after, "the file's identity changed: opened again");
        assertEquals(1_230_000, storeSpent("paid"), "and it reads the new file's month");
    }

    static void deleteStore(Path f) throws IOException { for (String end : List.of("", "-wal", "-shm")) Files.deleteIfExists(f.resolveSibling(f.getFileName() + end)); }   // beside the store, as Holds.setAside names them: the same side as the store (a path made again from its text is a test's own, and with every library encrypted a test's own path goes through the layer)

    // ---- round three: the store never hurts an answer ----

    /** Another connection to the store's file that holds its write lock, as another process writing it does. */
    static Connection writeLock(Path f) throws SQLException {
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + f);
        try (Statement st = c.createStatement()) { st.execute("BEGIN IMMEDIATE"); }
        return c;
    }

    @Test
    void aSettleTheStoreCannotTakeNowNeverDelaysTheAnswerKeepsItsHoldOutAndIsWrittenWhenTheStoreTakesIt(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);   // the store made, the month seeded
        assertEquals(30_000, storeSpent("paid"));
        held = calls.get() + 1;
        AtomicReference<Object> got = new AtomicReference<>();
        TestClock clock = new TestClock(); clock.forward = true; DriveClient.CLOCK = clock;
        Thread call = new Thread(() -> { try { got.set(new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20)); } catch (RuntimeException e) { got.set(e); } });
        call.start();
        long t0 = System.nanoTime();
        while (now.get() < 1 && System.nanoTime() - t0 < 5_000_000_000L) Thread.onSpinWait();   // at the model, its hold out
        Connection lock = writeLock(Holds.fileOf(store));   // another process writes the file from now, past every bound
        try {
            release.countDown();
            call.join(5_000);
            assertFalse(call.isAlive(), "the answer came back while the store was still being written by another");
            assertInstanceOf(ObjectNode.class, got.get(), "the answer came back");
            assertEquals(List.of(), clock.slept, "and its settle never waited for the store: tried once");
            assertEquals(1, Holds.pendingCount(store), "its settle is kept in the process");
            Holds.retryAll();   // a retry while the lock is still held: kept as it was
            assertEquals(1, Holds.pendingCount(store));
        } finally { try (Statement st = lock.createStatement()) { st.execute("ROLLBACK"); } lock.close(); }
        try (CapsStore raw = CapsStore.open(Holds.fileOf(store))) { assertTrue(raw.entryMonth("paid", Holds.month()).holding() > 0, "until it is written its hold stays out"); }
        Holds.retryAll();   // the lock gone: the retry writes it
        assertEquals(0, Holds.pendingCount(store));
        assertEquals(60_000, storeSpent("paid"), "the total holds the cost");
        assertEquals(0, storeHolding("paid"), "and no hold is out");
    }

    @Test
    void aLibraryClosedWhileAnotherWritesItsStoreTriesForTheBoundAndThenSaysWhatIsNotCounted(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);   // the store made, the month seeded
        held = calls.get() + 1;
        TestClock clock = new TestClock(); clock.forward = true; DriveClient.CLOCK = clock;
        Thread call = new Thread(() -> { try { new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20); } catch (RuntimeException e) { /* said by the asserts below */ } });
        call.start();
        long t0 = System.nanoTime();
        while (now.get() < 1 && System.nanoTime() - t0 < 5_000_000_000L) Thread.onSpinWait();   // at the model, its hold out
        Connection lock = writeLock(Holds.fileOf(store));   // another process writes the file from now, past every bound
        try {
            release.countDown();
            call.join(5_000);
            assertEquals(1, Holds.pendingCount(store), "its settle is kept in the process");
            assertEquals(List.of(), clock.slept, "the send itself never waited for the store");
            assertFalse(Holds.flushAtEnd(store, Holds.BUSY_MS), "the last try, the store still being written: not written, and said");
            assertTrue(clock.slept.stream().mapToLong(Long::longValue).sum() >= Holds.BUSY_MS, "it tried for its bound before it gave up, on the waits' clock: " + clock.slept);
            assertEquals(1, Holds.pendingCount(store), "kept still, for a later try");
        } finally { try (Statement st = lock.createStatement()) { st.execute("ROLLBACK"); } lock.close(); }
        assertTrue(Holds.flushAtEnd(store, Holds.BUSY_MS), "the lock gone: the last try writes it");
        assertEquals(0, Holds.pendingCount(store));
        assertEquals(60_000, storeSpent("paid"), "the total holds the cost");
        assertEquals(0, storeHolding("paid"), "and no hold is out");
    }

    @Test
    void aSendThatNeverLeftTheMachineCostsNothing(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "50", null);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        int before = calls.get();
        long spent = storeSpent("paid");
        ArrayNode big = M.createArrayNode(); big.addObject().put("role", "user").put("content", "hello ".repeat(2_000));
        // a stop asked before the send
        assertThrows(Stopping.Requested.class, () -> Stopping.within(() -> true, () -> new DriveClient(url(), "stand-in").chat(big, M.createArrayNode(), 50)));
        // the library's gate shut (a process that gave the library up)
        DriveClient.GATE = () -> "another process holds the library";
        after.add(() -> DriveClient.GATE = null);
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "stand-in").chat(big, M.createArrayNode(), 50));
        DriveClient.GATE = null;
        assertEquals(before, calls.get(), "the model saw no call");
        assertEquals(spent, storeSpent("paid"), "and the total did not move");
        assertEquals(0, storeHolding("paid"), "the holds given back");
    }

    @Test
    void anUncappedSendGoesOnWhateverTheStoreDoesAndACappedOneIsRefusedWithinTheBound(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, null, null);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);   // the store made
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
        Holds.retryAll();
        Path f = Holds.fileOf(store);
        Holds.BUSY_MS = 300;
        after.add(() -> Holds.BUSY_MS = 2_000);
        // busy: another process writes it past the bound
        Connection lock = writeLock(f);
        try {
            int before = calls.get();
            TestClock clock = new TestClock(); clock.forward = true; DriveClient.CLOCK = clock;
            new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
            assertEquals(List.of(), clock.slept, "the uncapped send was not held up: it never waited for the store");
            assertEquals(before + 1, calls.get(), "and the model answered it");
            long t0 = clock.now();
            Gated.Refused no = assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20));
            assertTrue(clock.now() - t0 >= 300, "a capped send is refused after the bound, on the test's clock: " + (clock.now() - t0));
            assertEquals(Holds.STORE_REFUSED, no.getMessage());
            assertEquals(Gated.Refused.STORE, no.kind);
        } finally { try (Statement st = lock.createStatement()) { st.execute("ROLLBACK"); } lock.close(); }
        Holds.retryAll();
        // unwritable: a file this user may read but not write
        Holds.close(store); Holds.serve(store);
        for (String end : List.of("", "-wal", "-shm")) { Path p = f.resolveSibling(f.getFileName() + end); if (Files.exists(p)) assertTrue(OnDisk.file(p).setWritable(false, false)); }
        after.add(() -> { for (String end : List.of("", "-wal", "-shm")) f.resolveSibling(f.getFileName() + end).toFile().setWritable(true, false); });
        assumeFalse(Files.isWritable(f), "a process that writes every file (root) cannot be kept from it");
        int before = calls.get();
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
        assertEquals(before + 1, calls.get(), "an uncapped send is answered with the store unwritable");
        assertEquals(Gated.Refused.STORE, assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20)).kind, "a capped one is refused");
        for (String end : List.of("", "-wal", "-shm")) f.resolveSibling(f.getFileName() + end).toFile().setWritable(true, false);
        Holds.close(store);   // what it kept is written now, the file writable again
        // unopenable: a file this user may not open at all (one another user's command made, rw-------)
        Holds.serve(store);
        assertTrue(OnDisk.file(f).setReadable(false, false) && OnDisk.file(f).setWritable(false, false));
        after.add(() -> { OnDisk.file(f).setReadable(true, false); OnDisk.file(f).setWritable(true, false); });
        Holds.close(store); Holds.serve(store);
        before = calls.get();
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
        assertEquals(before + 1, calls.get(), "an uncapped send is answered with the store unopenable");
        TestClock clock = new TestClock(); clock.forward = true; DriveClient.CLOCK = clock;
        assertEquals(Gated.Refused.STORE, assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20)).kind);
        assertEquals(List.of(), clock.slept, "a store that cannot be opened is not waited for");
        assertEquals("this user may not read or write it", Holds.cause(store, new IOException("[SQLITE_CANTOPEN]")), "the log says why");
        OnDisk.file(f).setReadable(true, false); OnDisk.file(f).setWritable(true, false);
    }

    /**
     * The one database inside a library's folder, catalog/spend-caps.db, is a library of a person's own: a library under an account service
     * never opens it, its node's gate keeps the caps (stage 1 of the file layer: what is in a library's folder that a layer cannot hold).
     */
    @Test
    void aLibraryUnderAnAccountServiceMakesNoCapsStoreInItsFolderAndOneOfAPersonsOwnDoes(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "500", null);   // priced, and capped
        Hosted.begin(store);
        try {
            new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
            assertFalse(Files.exists(Holds.fileOf(store)), "under a service: no caps store in the library's folder");
        } finally { Hosted.end(store); }
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        assertTrue(Files.exists(Holds.fileOf(store)), "a library of a person's own keeps its caps there");
    }

    @Test
    void manySettlesLeaveTheStoresRowsWhereTheyWere(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "500", null);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);
        long rows = rows();
        String body = "{\"model\":\"stand-in\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"max_tokens\":20}";
        for (int i = 0; i < 300; i++) {
            DriveClient.Room r = Holds.before(store, url(), "stand-in", body, Duration.ofMinutes(5));
            r.settle(200, "{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":10}}", "application/json", true);
        }
        assertEquals(rows, rows(), "300 settles later the store keeps the same rows: one total, no hold");
        assertEquals(301 * 30_000L, storeSpent("paid"));
    }

    @Test
    void underAServiceOnlyACallerThatSaysItWaitsIsToldNotNowAndTheLibrarysClientWaitsWithABackOff(@TempDir Path tmp) throws Exception {
        library(tmp);
        Holds.close(store); DriveClient.HOLD = null;   // under a service the node's gate holds every send
        Config.set("RESEARCHZOSHO_DRIVE", url()); Config.set("RESEARCHZOSHO_MODEL", "stand-in");
        Config.set(ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), "3/15");
        after.add(() -> { try { Config.set(ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), ""); Config.set("RESEARCHZOSHO_DRIVE", ""); Config.set("RESEARCHZOSHO_MODEL", ""); } catch (IOException e) { throw new IllegalStateException(e); } });
        boolean lanes = NodeGates.LANES;
        NodeGates.LANES = false;
        after.add(() -> NodeGates.LANES = lanes);
        AccountStore acc = AccountStore.open(tmp.resolve("accounts.db").toString());
        NodeGates gates = NodeGates.of(acc);
        after.add(() -> { gates.close(); acc.close(); });
        String body = "{\"model\":\"stand-in\",\"max_tokens\":100,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
        long most = Holds.mostMicros(url(), M.readTree(body), true, NodeGates.UNPRICED);
        acc.setCap("acct_ann", Caps.MONTH_DOLLARS, most + most / 2);   // room for one call's most, not two
        AccountStore.Use u = new AccountStore.Use(AccountStore.id("use_"), "acct_ann", "lib_acct_ann", SpendPurse.RESEARCH, "", "operator", "", 0, 0, -1, -1, "open", "", System.currentTimeMillis(), 0, 0);
        acc.addUse(u);
        Map<String, String> env = new HashMap<>(Map.of("RESEARCHZOSHO_DRIVE", url()));
        gates.rewrite(env, u.library());
        String gate = env.get("RESEARCHZOSHO_DRIVE");
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        held = calls.get() + 1;
        Thread first = new Thread(() -> { try { c.send(HttpRequest.newBuilder(URI.create(gate + "/v1/chat/completions")).header(Gated.USE, u.id()).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()); } catch (Exception e) { throw new IllegalStateException(e); } });
        first.start();
        long t0 = System.nanoTime();
        while (now.get() < 1 && System.nanoTime() - t0 < 5_000_000_000L) Thread.onSpinWait();   // its most held at the gate
        HttpResponse<String> waits = c.send(HttpRequest.newBuilder(URI.create(gate + "/v1/chat/completions")).header(Gated.USE, u.id()).header(Gated.WAITS, "1").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, waits.statusCode(), "a caller that waits is told not now");
        assertTrue(waits.body().contains(Gated.MARK) && waits.body().contains("\"wait\":true") && waits.body().contains("{waited}"), waits.body());
        // a library of the last version, the reranker, a program's own client: as before 0.8.5 when the room is full, refused at the cap
        HttpResponse<String> old = c.send(HttpRequest.newBuilder(URI.create(gate + "/v1/chat/completions")).header(Gated.USE, u.id()).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(402, old.statusCode(), "any other caller: refused, never a 409 it cannot read");
        Gated.Refused said = assertThrows(Gated.Refused.class, () -> Gated.throwIfRefused(old.statusCode(), old.body()));
        assertEquals(Gated.Refused.CAP, said.kind, "and an earlier library reads it as the cap it is: " + said.getMessage());
        assertEquals("This work was stopped: this account has spent $0.00 of its " + Caps.dollars(most + most / 2) + " for this month, and its other work holds what is left just now. Resume it once that work ends; whoever runs the service can raise the cap.",
                said.getMessage(), "what is so: what was spent, the cap, and that other work holds the rest; never a next step that would fit");
        assertEquals(Crews.DriveState.ANSWERS, Crews.driveState(gate, "stand-in", Duration.ofSeconds(5)), "the pre-run probe: the server answers");
        assertTrue(Crews.gateSaid(409, waits.body()) && Crews.gateSaid(402, old.body()) && !Crews.gateSaid(402, "{\"error\":{\"message\":\"no credit\"}}"), "a gate's own no is the server answering; a provider's 402 is not");
        // the library's own drive client: it waits, asks again after a second, and goes on when the room is there
        TestClock clock = new TestClock();
        DriveClient.CLOCK = clock;
        AtomicReference<Object> got = new AtomicReference<>();
        Thread mine = new Thread(() -> { try { got.set(Gated.under(u.id(), Gated.BACKGROUND, null, () -> new DriveClient(gate, "stand-in").chat(hello(), M.createArrayNode(), 100))); } catch (Exception e) { got.set(e); } });
        mine.start();
        assertTrue(clock.paused.await(5, TimeUnit.SECONDS), "told not now, it waits");
        release.countDown();   // the first call ends: its hold given back at the gate
        first.join(5_000); mine.join(5_000);
        assertInstanceOf(ObjectNode.class, got.get(), "and is answered: " + got.get());
        assertEquals(List.of(1_000L), clock.slept, "after a second's back-off, not a quarter second");
        Map<String, List<String>> last = heard.get(heard.size() - 1);
        for (String own : List.of(Gated.WAITS, Gated.LANG, Gated.USE, Gated.LANE))
            assertTrue(last.keySet().stream().noneMatch(k -> k.equalsIgnoreCase(own)), "the gate's own " + own + " stays at the gate: " + last.keySet());
    }

    @Test
    void aResumeGivesBackItsKeptCallsThroughTheCheckpointAndItsCostTakesInEveryModelItRanOn(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry paid = ModelEntries.put("paid", url(), "stand-in", "100/200/10", null, null, null);
        ModelEntries.Entry other = ModelEntries.put("other", url(), "other-model", "300/600/30", null, null, null);
        String cached = "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10000,\"prompt_tokens_details\":{\"cached_tokens\":9000},\"completion_tokens\":10,\"total_tokens\":10010}}";
        // the first run, on paid: two calls kept by its checkpoint; it stops and writes its line
        Researcher first = new Researcher(Researcher.drive(url(), "stand-in"), new ResearcherTest.FakeTools(), s -> { }, 1);
        first.entry(paid);
        try (Checkpoint cp = Checkpoint.open(store, "J-0007", "research", "b"); var lane = Checkpoint.lane("main")) {
            Researcher.Drive d = cp.seat(Researcher.drive(url(), "stand-in"));
            DriveClient.countInto(first.usage);
            bodies.add(cached); bodies.add(cached);
            d.chat(hello(), M.createArrayNode(), 20, null);
            d.chat(hello(), M.createArrayNode(), 20, null);
            DriveClient.stopCounting();
        }
        Spend.record(store, "J-0007", "", paid, first.fresh(), first.freshCost(), 0, Jobs.CAPPED, "research");
        int before = calls.get();
        // taken up again, best judgement on another model now: the two kept calls given back by the checkpoint, one made now
        Researcher again = new Researcher(Researcher.drive(url(), "other-model"), new ResearcherTest.FakeTools(), s -> { }, 1);
        again.entry(other);
        again.spentBefore(Spend.jobCost(store, "J-0007", null, "research"));   // as the daemon's resume does: every model it ran on
        try (Checkpoint cp = Checkpoint.open(store, "J-0007", "research", "b"); var lane = Checkpoint.lane("main")) {
            assertTrue(cp.resumed());
            Researcher.Drive d = cp.seat(Researcher.drive(url(), "other-model"));
            DriveClient.countInto(again.usage);
            bodies.add(cached);
            d.chat(hello(), M.createArrayNode(), 20, null);
            d.chat(hello(), M.createArrayNode(), 20, null);
            d.chat(hello(), M.createArrayNode(), 20, null);
            DriveClient.stopCounting();
        }
        assertEquals(before + 1, calls.get(), "the two kept calls were given back, one was made");
        assertEquals(10_000, again.fresh()[0], "its own count: the one call made now");
        assertEquals(30_000, again.usage()[0], "its whole count holds the given-back calls too");
        Spend.record(store, "J-0007", "I-0001", other, again.fresh(), again.freshCost(), 90, "filed", "research");
        double whole = 2 * paid.cost(10_000, 9_000, 10) + other.cost(10_000, 9_000, 10);
        assertEquals(whole, Spend.monthTotal(store, "paid") + Spend.monthTotal(store, "other"), 1e-9, "each call once, on its own model, at the price it was made at");
        assertEquals(whole, again.wholeCost(), 1e-9, "the report's cost takes in the run's calls on paid as well");
    }

    @Test
    void aStopWhileASendOfAnAdapterWaitsForRoomIsAStopAndTheHostedProbeIsHeldAndCounted(@TempDir Path tmp) throws Exception {
        library(tmp);
        StubHold h = new StubHold();   // no room: the send waits for it
        DriveClient.HOLD = h;
        TestClock clock = new TestClock();
        DriveClient.CLOCK = clock;
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Object> got = new AtomicReference<>();
        ObjectNode body = M.createObjectNode(); body.put("model", "claude-made-up"); body.set("messages", hello()); body.put("max_tokens", 20);
        Thread t = new Thread(() -> { try { got.set(Stopping.within(stop::get, () -> new Anthropic("http://127.0.0.1:9", "made-up-key").chat("claude-made-up", body, Duration.ofMinutes(1)))); } catch (RuntimeException e) { got.set(e); } });
        t.start();
        assertTrue(clock.paused.await(5, TimeUnit.SECONDS), "it waits for room");
        stop.set(true); DriveClient.givenBack();
        t.join(5_000);
        assertInstanceOf(Stopping.Requested.class, got.get(), "Anthropic's adapter passes the stop on as a stop, never as a failure to reach it: " + got.get());
        // the pre-run probe of a priced model: held and settled as any send
        Holds.serve(store);
        DriveClient.CLOCK = new TestClock();
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        assertEquals(Crews.DriveState.ANSWERS, Crews.driveState(url(), "stand-in", Duration.ofSeconds(5)));
        assertEquals(30_000, storeSpent("paid"), "the probe's cost is counted");
        assertEquals(0, storeHolding("paid"));
    }

    // ---- round four ----

    /** A stand-in that reads a request and keeps it, answering nothing within the call's limit, as a provider working on it does. */
    HttpServer keeper(AtomicInteger read, CountDownLatch let) throws IOException {
        HttpServer h = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        h.setExecutor(Executors.newCachedThreadPool());
        h.createContext("/", x -> { x.getRequestBody().readAllBytes(); read.incrementAndGet(); try { let.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } x.close(); });
        h.start();
        after.add(() -> { let.countDown(); h.stop(0); });
        return h;
    }

    @Test
    void aNativeSendThatReachedTheProviderAndThenFailedIsCountedAtTheEstimateAndOneThatNeverConnectedIsNot(@TempDir Path tmp) throws Exception {
        library(tmp);
        AtomicInteger read = new AtomicInteger();
        CountDownLatch let = new CountDownLatch(1);
        HttpServer h = keeper(read, let);
        for (String api : List.of("api.anthropic.com", "api.openai.com")) {
            String gateShaped = "http://127.0.0.1:" + h.getAddress().getPort() + Gated.PATH + "https/" + api;   // the adapter's address, as a node's gate gives it
            String model = api.contains("anthropic") ? "claude-made-up" : "gpt-made-up";
            ModelEntries.put(model, gateShaped, model, "1000/2000", null, "50", null);
            int before = read.get();
            assertThrows(RuntimeException.class, () -> new DriveClient(gateShaped, model).timeLimit(Duration.ofMillis(300)).chat(hello(), M.createArrayNode(), 20));
            assertEquals(before + 1, read.get(), api + ": the provider read the request");
            long spent = Holds.storeOf(store).entryMonth(model, Holds.month()).spent();
            assertTrue(spent > 0, api + ": counted at the estimate, never at nothing: " + spent);
            assertEquals(0, Holds.storeOf(store).entryMonth(model, Holds.month()).holding(), api);
            // the same adapter where nothing answers the connection: it never reached anyone, and costs nothing
            String closed = "http://127.0.0.1:1" + Gated.PATH + "https/" + api;
            ModelEntries.put(model + "-closed", closed, model, "1000/2000", null, "50", null);
            assertThrows(RuntimeException.class, () -> new DriveClient(closed, model).timeLimit(Duration.ofMillis(300)).chat(hello(), M.createArrayNode(), 20));
            assertEquals(0, Holds.storeOf(store).entryMonth(model + "-closed", Holds.month()).spent(), api + ": a send that never connected costs nothing");
        }
    }

    @Test
    void anUncappedSendInASeededMonthIsKeptWhileTheStoreIsBusyAndKeptSettlesAreWritten(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "5", null);
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, null, null);
        ModelEntries.put("other", url(), "other-model", "1000/2000", null, null, null);
        new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 20);   // the store made
        for (String e : List.of("open", "other")) Holds.storeOf(store).seed(CapsStore.ENTRY, e, Holds.month(), 0);   // their months begun
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
        new DriveClient(url(), "other-model").chat(hello(), M.createArrayNode(), 20);
        assertEquals(30_000, storeSpent("open"));
        Connection lock = writeLock(Holds.fileOf(store));
        try {
            new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);   // a settle kept
            assertEquals(1, Holds.pendingCount(store));
            int before = calls.get();
            new DriveClient(url(), "other-model").chat(hello(), M.createArrayNode(), 20);   // with that kept and the store busy: kept too, never dropped
            assertEquals(before + 1, calls.get(), "answered");
            assertEquals(2, Holds.pendingCount(store), "the uncapped send's cost is kept like the other");
        } finally { try (Statement st = lock.createStatement()) { st.execute("ROLLBACK"); } lock.close(); }
        Holds.retryAll();
        assertEquals(0, Holds.pendingCount(store));
        assertEquals(60_000, storeSpent("open"), "both of open's sends in its total");
        assertEquals(60_000, storeSpent("other"), "and both of other's");
    }

    @Test
    void aProbeRefusedAtTheCapLeavesTheJobAloneAndAKeptSettleOfAStoreSetAsideIsDropped(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.50", null);
        Spend.record(store, "J-0001", "", e, new long[]{100, 0, 100}, 0.50, 1, "filed", "research");   // the cap spent
        List<String> told = new ArrayList<>();
        Holds.CAP_JOB = (job, said) -> { told.add(said); return true; };
        long[] count = new long[6];
        Holds.runStarts(count, "J-0002", ""); DriveClient.countInto(count);
        try { assertEquals(Crews.DriveState.ANSWERS, Crews.driveState(url(), "stand-in", Duration.ofSeconds(5)), "the probe takes the cap's no as the model answering"); }
        finally { DriveClient.stopCounting(); Holds.runEnds(count); }
        assertEquals(List.of(), told, "and the job is not stopped with the probe's figures: its first real step is what stops it");
        // a settle kept for a store that is set aside and made again: dropped, never added to the new file
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, null, null);
        Holds.storeOf(store).seed(CapsStore.ENTRY, "open", Holds.month(), 0);
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);   // counted: open's month begun
        assertEquals(30_000, storeSpent("open"));
        Connection lock = writeLock(Holds.fileOf(store));
        try {
            new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);   // its settle kept
            assertEquals(1, Holds.pendingCount(store));
            Holds.setAside(store, new IOException("a test sets it aside"));
            assertEquals(0, Holds.pendingCount(store), "dropped with the old file");
        } finally { try (Statement st = lock.createStatement()) { st.execute("ROLLBACK"); } lock.close(); }
        Holds.retryAll();
        assertEquals(0.06, Spend.monthTotal(store, "open"), 1e-9, "the ledger holds both sends' lines");
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, "5", null);   // a cap set: the new store's month begins from the ledger at this send
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 20);
        assertEquals(90_000, storeSpent("open"), "the kept send counted once, from the ledger's seed, never twice");
    }

    @Test
    void theRulesEdgeInALibraryOfOnesOwnASendWhoseMostMakesTheCapExactlyStartsAndOneMillionthMoreDoesNot(@TempDir Path tmp) throws Exception {
        library(tmp);
        CapsStore s = Holds.storeOf(store);
        String month = Holds.month();
        s.seed(CapsStore.ENTRY, "edge", month, 400_000);
        String fits = s.reserve("edge", 500_000, "", -1, 100_000, month, System.currentTimeMillis() + 60_000);
        assertFalse(fits.startsWith("!") || fits.startsWith("~"), "spent and its most exactly the cap: it starts: " + fits);
        s.release(fits);
        assertEquals("!entry", s.reserve("edge", 500_000, "", -1, 100_001, month, System.currentTimeMillis() + 60_000), "one millionth more: it does not");
        assertEquals(Caps.Room.START, Caps.room(400_000, 0, 100_000, 500_000));
        assertEquals(Caps.Room.CAPPED, Caps.room(400_000, 0, 100_001, 500_000));
        assertEquals(Caps.Room.NOT_NOW, Caps.room(300_000, 100_001, 100_000, 500_000));
        assertEquals(Caps.Room.START, Caps.room(300_000, 100_000, 100_000, 500_000));
    }

    @Test
    void aRefusalOfNoKindIsAnotherAndASuspendedAccountsIsTheGatesNeverACap(@TempDir Path tmp) throws Exception {
        library(tmp);
        assertEquals(Gated.Refused.OTHER, new Gated.Refused("no").kind);
        assertEquals(Gated.Refused.OTHER, new DriveClient.NotServed("The router has no provider left for this model.").kind);
        Crews.Step router = Crews.step(store, "reading", () -> { throw new DriveClient.NotServed("The router has no provider left for this model."); });
        Crews.nightEnded(store, List.of(router), true);
        assertEquals("The nightly work of " + Chrome.now().day(LocalDate.now().toString()) + " was not all done: reading was not done. The router has no provider left for this model.", Crews.cappedSaid(store));
        Gated.Refused suspended = assertThrows(Gated.Refused.class, () -> Gated.throwIfRefused(402, "{\"" + Gated.MARK + "\":true,\"error\":{\"code\":\"account_inactive\",\"message\":\"This account is suspended.\"}}"));
        assertEquals(Gated.Refused.GATE, suspended.kind, "a suspended account's 402 is the gate's own no");
        Gated.Refused capped = assertThrows(Gated.Refused.class, () -> Gated.throwIfRefused(402, "{\"" + Gated.MARK + "\":true,\"error\":{\"code\":\"budget_exceeded\",\"message\":\"This work stopped at its cap.\"}}"));
        assertEquals(Gated.Refused.CAP, capped.kind);
    }

    @Test
    void theProvidersFigureIsToldOnlyToWhoMayChangeTheLibrarysSettings(@TempDir Path tmp) throws Exception {
        library(tmp);
        Patrons.Patron anonymous = Patrons.Patron.from(M.createObjectNode());
        Patrons.Patron person = Patrons.Patron.PERSON;
        Patrons.Patron web = Patrons.Patron.from(M.createObjectNode().set("patron", M.createObjectNode().put("did", "web")));
        Patrons.Patron reader = Patrons.Patron.from(M.createObjectNode().set("patron", M.createObjectNode().put("did", "did:example:reader")));
        Phones.Paired p = Phones.redeem(Phones.pairingCode("pixel", 0.30).code());
        Patrons.Patron phone = PhoneRules.patron(p.phone());
        Patrons.setDefault(store, Patrons.Level.read);   // a shared library whose readers may read
        assertTrue(Holds.ownerAsks(store, person, false), "the person at the terminal");
        assertTrue(Holds.ownerAsks(store, web, false), "the web page where no sign-in is asked");
        assertFalse(Holds.ownerAsks(store, reader, false), "a reader who may only read");
        assertFalse(Holds.ownerAsks(store, anonymous, false), "nor anyone the library lets only read");
        assertFalse(Holds.ownerAsks(store, phone, true), "never a phone");
        Patrons.setDefault(store, Patrons.Level.write);
        assertTrue(Holds.ownerAsks(store, anonymous, false), "a program on the machine, where the library lets it write (and set its keys)");
        assertTrue(Holds.ownerAsks(store, reader, false), "a reader the library lets write, who may set its settings too");
        // a phone files on OpenRouter: told nothing of the key, and the key's address is not asked
        String drive = "https://openrouter.ai/api/v1";
        Config.set(DriveClient.hostKeySetting("openrouter.ai"), "made-up-router-key");
        after.add(() -> { try { Config.set(DriveClient.hostKeySetting("openrouter.ai"), ""); } catch (IOException e) { throw new IllegalStateException(e); } });
        ModelEntries.put("router", drive, "made-up/model", "3/15", null, "50", null);
        List<String> asked = new ArrayList<>();
        ProviderLeft.WAIT = ProviderLeft.THREAD;
        OutsideServices.HTTP = r -> { asked.add(r.url()); return keyAnswer("10", "8.75"); };
        ObjectNode a = M.createObjectNode().put("question", "Who built the harbour's first quay?").put("model", "router");
        a.set("patron", LibrarianDaemon.patronNode(phone));
        ObjectNode r = new LibraryProtocol(store).research(a);
        assertFalse(r.path("cost").path("said").asText().contains("OpenRouter"), r.toString());
        assertEquals(List.of(), asked, "no request to the key's address");
    }


    @Test
    void aLedgerThatCannotBeReadBeginsNoMonthAtNothingAndAnUncappedCallGoesOn(@TempDir Path tmp) throws Exception {
        library(tmp);
        ModelEntries.Entry e = ModelEntries.put("paid", url(), "stand-in", "1000/2000", null, "0.50", null);
        ModelEntries.put("open", url(), "open-model", "1000/2000", null, null, null);
        Spend.record(store, "J-0001", "", e, new long[]{100, 0, 100}, 0.45, 1, "filed", "research");
        Path ledger = Spend.file(store);
        assertTrue(OnDisk.file(ledger).setReadable(false, false));
        after.add(() -> OnDisk.file(ledger).setReadable(true, false));
        assumeFalse(Files.isReadable(ledger), "a process that reads every file (root) cannot be kept from it");
        Gated.Refused no = assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100));
        assertEquals("The library could not check its spending caps just now, so the call was not made. Ask again in a minute.", no.getMessage(), "never a month begun at nothing, where $0.45 of $0.50 is spent");
        assertEquals(0, calls.get());
        new DriveClient(url(), "open-model").chat(hello(), M.createArrayNode(), 100);
        assertEquals(1, calls.get(), "a call with no cap on it goes on");
        OnDisk.file(ledger).setReadable(true, false);
        assertThrows(Gated.Refused.class, () -> new DriveClient(url(), "stand-in").chat(hello(), M.createArrayNode(), 100), "readable again: the month begins at what it holds, and $0.45 leaves no room");
        assertEquals(450_000, storeSpent("paid"));
    }

    @Test
    void aStoreOfTheLastVersionKeepsItsHoldsAndItsUsageAndTakesTheNewColumns(@TempDir Path tmp) throws Exception {
        Path db = tmp.resolve("accounts.db");
        String month = AccountStore.month(System.currentTimeMillis());
        // a service's store as 0.8.4 wrote it: its steps to 14, a hold and what a use spent
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            try (var st = c.createStatement()) { st.execute("CREATE TABLE IF NOT EXISTS schema_steps (step INTEGER PRIMARY KEY, applied_at BIGINT NOT NULL)"); }
            for (AccountSchema.Step step : AccountSchema.STEPS) {
                if (step.number() > 14) continue;
                try (PreparedStatement p = c.prepareStatement("INSERT INTO schema_steps (step, applied_at) VALUES (?, 0)")) { p.setInt(1, step.number()); p.executeUpdate(); }
                for (String sql : step.sql()) try (var st = c.createStatement()) { st.execute(sql); }
            }
            try (var st = c.createStatement()) {
                st.execute("INSERT INTO reserved (id, account_id, use_id, micros, at) VALUES ('r_old', 'acct', 'use_1', 60000, " + System.currentTimeMillis() + ")");
                st.execute("INSERT INTO usage (id, at, month, account_id, library_id, use_id, kind, payer, entry, tokens_in, tokens_cached, tokens_out, quantity, bytes, micros, estimated) VALUES ('u_old', "
                        + System.currentTimeMillis() + ", '" + month + "', 'acct', 'lib', 'use_1', 'model', 'operator', 'default', 1, 0, 1, 1, 0, 10000, 0)");
                st.execute("INSERT INTO usage_month (account_id, month, kind, payer, quantity, tokens, bytes, micros, estimated) VALUES ('acct', '" + month + "', 'model', 'operator', 1, 2, 0, 10000, 0)");
            }
        }
        try (AccountStore s = AccountStore.open(db.toString())) {
            assertEquals(10_000, s.useSpentBy("use_1", "operator"), "what the use spent is as it was");
            assertEquals("~use", s.reserve("acct", "use_1", 40_000, 100_000, -1, month), "the hold written before is held: $0.01 spent, $0.06 held and $0.04 more pass $0.10");
            s.unreserve("r_old");
            String now = s.reserve("acct", "use_1", 40_000, 100_000, -1, month);
            assertFalse(now.startsWith("~") || now.startsWith("!"), now);
            String held = s.reserve("acct", "use_2", 5_000, -1, -1, month, System.currentTimeMillis() + 60_000);   // the new columns: who holds it, until when
            assertFalse(held.startsWith("!") || held.startsWith("~"), held);
        }
    }

    @Test
    void aRedirectToTheSameHostIsFollowedAndAKeyIsNeverSentOnToAnotherHost() throws Exception {
        List<String> elsewhere = new ArrayList<>(), here = new ArrayList<>();
        HttpServer other = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        other.createContext("/", x -> { elsewhere.add(x.getRequestURI() + " " + x.getRequestHeaders().getFirst("Authorization")); byte[] b = "{\"data\":{\"usage\":0,\"limit\":10,\"limit_remaining\":10}}".getBytes(StandardCharsets.UTF_8); x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); x.close(); });
        other.start();
        HttpServer key = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        key.createContext("/away", x -> { x.getResponseHeaders().set("Location", "http://127.0.0.1:" + other.getAddress().getPort() + "/api/v1/auth/key"); x.sendResponseHeaders(302, -1); x.close(); });
        key.createContext("/moved", x -> { x.getResponseHeaders().set("Location", "/api/v1/auth/key"); x.sendResponseHeaders(301, -1); x.close(); });
        key.createContext("/api/v1/auth/key", x -> { here.add(x.getRequestHeaders().getFirst("Authorization")); byte[] b = "{\"data\":{\"usage\":1,\"limit\":10,\"limit_remaining\":9}}".getBytes(StandardCharsets.UTF_8); x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); x.close(); });
        key.start();
        try {
            String at = "http://127.0.0.1:" + key.getAddress().getPort();
            OutsideServices.Res same = OutsideServices.send(new OutsideServices.Req("GET", at + "/moved", Map.of("Authorization", "Bearer made-up-router-key"), null));
            assertEquals(200, same.status(), "a redirect to the same host is followed, as before");
            assertEquals(List.of("Bearer made-up-router-key"), here);
            assertEquals(9, OutsideServices.openRouterKey(same).remaining(), 1e-9);
            OutsideServices.Res r = OutsideServices.send(new OutsideServices.Req("GET", at + "/away", Map.of("Authorization", "Bearer made-up-router-key"), null));
            assertEquals(302, r.status(), "to another host with a key: the redirect is the answer");
            assertEquals(List.of(), elsewhere, "and the key went nowhere else");
            assertNull(OutsideServices.openRouterKey(r), "so nothing is said of what is left");
            OutsideServices.Res open = OutsideServices.send(new OutsideServices.Req("GET", at + "/away", Map.of(), null));
            assertEquals(200, open.status(), "a request with no key is followed to another host, as before");
            assertEquals(1, elsewhere.size());
        } finally { key.stop(0); other.stop(0); }
    }
}
