package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.tools.PageCheck;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ctrl-C at the terminal stops {@code researchzosho quick} and {@code verify} on the library on this computer (2026-12-04): the process's end
 * stops the call, waits for it to write what it spent, and says it was stopped; the command prints nothing more. What Ctrl-C runs is the
 * hook the command puts in place while the call runs, run here by the test; the real signal is shown in a real process, not here.
 */
class QuickStopTerminalTest {
    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    final AtomicLong clock = new AtomicLong(1_000);
    final ExecutorService other = Executors.newSingleThreadExecutor();
    final CountDownLatch inFlight = new CountDownLatch(1), go = new CountDownLatch(1);
    final Runnable held = () -> { inFlight.countDown(); try { go.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
    final List<Thread> hooks = new CopyOnWriteArrayList<>();
    final ByteArrayOutputStream said = new ByteArrayOutputStream();
    private PrintStream errWas;
    private Runnable quietWas;
    /** How many times the hook turned the model client's notes down: the test's own count, so that no logger of the suite's is changed. */
    final AtomicInteger quieted = new AtomicInteger();

    @BeforeEach void home() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
        Remote.Interruptible.ADD = hooks::add;
        Remote.Interruptible.REMOVE = hooks::remove;
        errWas = Remote.Interruptible.ERR;
        Remote.Interruptible.ERR = new PrintStream(said, true, StandardCharsets.UTF_8);
        quietWas = Remote.Interruptible.QUIET;
        Remote.Interruptible.QUIET = quieted::incrementAndGet;
    }

    @AfterEach void restore() {
        go.countDown();
        other.shutdownNow();
        Remote.Interruptible.ADD = Remote.Interruptible::addHook;
        Remote.Interruptible.REMOVE = Remote.Interruptible::removeHook;
        Remote.Interruptible.ERR = errWas;
        Remote.Interruptible.QUIET = quietWas;
        LibraryProtocol.QUICK_PARTS = null; LibraryProtocol.VERIFY_PARTS = null;
        System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate();
    }

    record Ran(int code, String out, String err) { }

    /** The command as the terminal runs it on this computer's library, on another thread; stdin {@code in}. */
    Future<Ran> command(String in, String... words) {
        String[] args = new String[words.length + 1];
        args[0] = "librarian";
        System.arraycopy(words, 0, args, 1, words.length);
        return other.submit(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
            int code = words[0].equals("verify") ? Remote.verify(args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8), Remote.local(store), new ByteArrayInputStream(in.getBytes(StandardCharsets.UTF_8)))
                    : Remote.run(args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8), Remote.local(store));
            return new Ran(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        });
    }

    JsonNode lastLine() throws Exception { List<JsonNode> l = Spend.lines(store); return l.get(l.size() - 1); }

    @Test
    void ctrlCStopsAQuickAnswerWaitsForItsLineAndSaysSoOnce() throws Exception {
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2), x -> ContentOffer.Harm.NONE);
        model.beforeProposal = held;
        Future<Ran> f = command("", "quick", QuickTurnTest.Q, "--model", "priced");
        assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the answer is under way");
        assertEquals(1, hooks.size(), "a hook for the process's end while the call runs");
        int prompts = model.prompts.size();
        hooks.get(0).run();   // what Ctrl-C runs
        assertEquals("stopped", lastLine().path("status").asText(), "the line was written before the hook let the process end");
        assertEquals(Remote.Interruptible.STOPPED, said.toString(StandardCharsets.UTF_8).strip(), "said once, by the process's end");
        assertEquals(1, quieted.get(), "the model client's note of the request it gave up is kept off the terminal: its notes are turned down as the stop begins");
        Ran r = f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
        assertEquals(1, r.code());
        assertEquals("", r.out(), "no answer printed");
        assertFalse(r.err().contains("Stopped"), "the command says nothing more: " + r.err());
        assertEquals(prompts, model.prompts.size(), "no model call after Ctrl-C");
        assertEquals(List.of(), hooks, "the hook is taken away when the call has ended");
    }

    @Test
    void ctrlCStopsADraftCheckTheSameWay() throws Exception {
        LibraryProtocol.VERIFY_PARTS = (e, l) -> new Verify.Parts(model, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2));
        model.beforeJudge = held;
        Path draft = Files.writeString(tmp.resolve("draft.md"), QuickStopTest.DRAFT);
        Future<Ran> f = command("", "verify", draft.toString(), "--model", "priced");
        assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the check is under way");
        hooks.get(0).run();
        assertEquals("verify", lastLine().path("kind").asText());
        assertEquals("stopped", lastLine().path("status").asText());
        Ran r = f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
        assertEquals(1, r.code());
        assertEquals("", r.out());
        assertEquals(Remote.Interruptible.STOPPED, said.toString(StandardCharsets.UTF_8).strip());
    }

    /** What must not change: a call that ends by itself takes its hook away, says nothing of a stop, and prints its answer. */
    @Test
    void aCallThatEndsByItselfIsAsBefore() throws Exception {
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2), x -> ContentOffer.Harm.NONE);
        Ran r = command("", "quick", QuickTurnTest.Q, "--model", "priced").get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().startsWith("The Brooklyn Bridge opened on May 24, 1883 [1]."), r.out());
        assertEquals(List.of(), hooks);
        assertEquals("", said.toString(StandardCharsets.UTF_8));
        assertEquals("answered", lastLine().path("status").asText());
    }
}
