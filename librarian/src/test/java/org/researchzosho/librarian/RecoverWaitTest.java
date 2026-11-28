package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.ModelStandIn;
import org.researchzosho.drive.ModelWait;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A run whose model goes away waits for it and goes on (0.8.5), on the library's own job line, against a stand-in model server that drops
 * every request and then answers again. It waits where it is, says so in every view, and goes on with its clock still; a kind that keeps
 * its work leaves its worker after a while and waits in line, the housekeeping runs meanwhile, and it goes on from its kept work first
 * when its model answers; a person stops a run that waits; a service restarted while runs wait brings them back waiting; and two runs in
 * line with the model down do not ask the server over and over. Every wait is counted (dropped requests, latches), never timed.
 */
class RecoverWaitTest {
    static final ObjectMapper M = new ObjectMapper();
    private long[] pace;
    private long park, kept, step, look;
    private Predicate<String> probe;
    private BiConsumer<String, String> deferred;

    @BeforeEach void quick() {
        pace = ModelWait.PACE_MS; park = ModelWait.PARK_MS; kept = Jobs.PROBE_KEPT_MS; step = Jobs.MODEL_STEP_MS; look = Jobs.MODEL_LOOK_MS; probe = Jobs.PROBE; deferred = Jobs.DEFERRED;
        ModelWait.PACE_MS = new long[]{20}; Jobs.PROBE_KEPT_MS = 0; Jobs.MODEL_STEP_MS = 10; Jobs.MODEL_LOOK_MS = 20;
    }
    @AfterEach void asItWas() { ModelWait.PACE_MS = pace; ModelWait.PARK_MS = park; Jobs.PROBE_KEPT_MS = kept; Jobs.MODEL_STEP_MS = step; Jobs.MODEL_LOOK_MS = look; Jobs.PROBE = probe; Jobs.DEFERRED = deferred; }

    static ArrayNode hello() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "hello"); return m; }

    static LibraryStore store(Path tmp) throws Exception { LibraryStore s = new LibraryStore(tmp.resolve("lib")); s.init(); return s; }

    static ObjectNode ask(String q) { return M.createObjectNode().put("question", q); }

    static void until(Jobs jobs, String id, String state) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < end) { ObjectNode j = jobs.get(id); if (j != null && state.equals(j.path("state").asText())) return; Thread.sleep(10); }
        fail(id + " did not come to " + state + ": " + jobs.get(id));
    }

    @Test
    void aRunWaitsWhereItIsSaysSoInEveryViewAndGoesOnWithItsClockStill(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        try (ModelStandIn m = new ModelStandIn()) {
            Jobs.PROBE = d -> m.mode() == ModelStandIn.Mode.UP;
            CountDownLatch firstDone = new CountDownLatch(1), gone = new CountDownLatch(1);
            long[] clock = new long[3];
            AtomicReference<Jobs> ref = new AtomicReference<>();
            Jobs jobs = new Jobs(store, (j, d) -> ModelWait.within(ref.get().waitFor(j), () -> {
                long opened = System.currentTimeMillis();   // before the checkpoint opens: its clock starts inside this one's
                try (Checkpoint cp = Checkpoint.open(store, j.path("job_id").asText(), j.path("kind").asText(), "b")) {
                    DriveClient c = new DriveClient(m.url(), "stand-in");
                    String first = c.chat(hello(), null, 20).path("content").asText();
                    firstDone.countDown();
                    try { gone.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                    String second = c.chat(hello(), null, 20).path("content").asText();
                    long run = cp.runMs(), paused = ModelWait.current().pausedMs(), wall = System.currentTimeMillis() - opened;
                    clock[0] = run; clock[1] = paused; clock[2] = wall;
                    return first + " / " + second;
                }
            }), List.of(m.url()), 1);
            ref.set(jobs);
            jobs.start();
            try {
                String id = jobs.submit("research", "person", ask("How were the gears cut?"));
                assertTrue(firstDone.await(10, TimeUnit.SECONDS));
                m.mode(ModelStandIn.Mode.GONE);
                gone.countDown();
                assertTrue(m.missedAtLeast(4), "the run met the outage and looked again");
                long end = System.currentTimeMillis() + 20_000;   // and the record says it waits: what the wait wrote (other looks reach the stand-in too)
                while (!jobs.get(id).path("model_away").isObject() && System.currentTimeMillis() < end) Thread.sleep(10);
                ObjectNode v = Jobs.view(jobs.get(id));
                assertEquals("running", v.path("state").asText(), "it waits where it is: still running, its worker its own");
                String said = v.path("waiting_for_model").path("said").asText();
                assertTrue(said.startsWith("waiting for the model since ") && said.endsWith("; it goes on when the model answers"), v.toString());
                assertTrue(LibrarianCli.jobRow(v).contains(said), "the jobs line says it: " + LibrarianCli.jobRow(v));
                assertTrue(Pages.jobLine(v).contains("waiting for the model"), Pages.jobLine(v));
                assertTrue(Jobs.waitingSaid(store, Chrome.ENGLISH).startsWith("A run waits for the model since "), "the status and the Help say it");
                assertEquals(1, jobs.line().running(), "a waiting run is work: the library does not read quiet");
                m.mode(ModelStandIn.Mode.UP);
                until(jobs, id, "done");
                ObjectNode done = jobs.get(id);
                assertEquals("an answer / an answer", done.path("result").asText(), "the same step, asked again, and the run went on");
                assertFalse(done.has("model_away"), "no wait left on the record");
                assertTrue(done.path("model_waited_ms").asLong() > 0, "how long it waited is kept, for its report: " + done);
                assertEquals("", Jobs.waitingSaid(store, Chrome.ENGLISH));
                assertTrue(clock[1] >= 20, "it waited at least one look: " + clock[1]);
                assertTrue(clock[2] - clock[0] >= clock[1] - 2, "the wait is left out of the run's clock: wall " + clock[2] + " ms, run " + clock[0] + " ms, waited " + clock[1] + " ms");
            } finally { jobs.stop(); }
        }
    }

    @Test
    void aLongWaitParksTheRunTheHousekeepingGoesOnAndTheRunGoesOnFirstFromItsKeptWork(@TempDir Path tmp) throws Exception {
        ModelWait.PARK_MS = 150;
        LibraryStore store = store(tmp);
        try (ModelStandIn m = new ModelStandIn()) {
            Jobs.PROBE = d -> m.mode() == ModelStandIn.Mode.UP;
            // gone: the first run's second call waits until the test has sent the model away; else, on a busy machine, the run made that
            // call before the test did, and finished instead of waiting for its model (seen with four test processes on four cores)
            CountDownLatch firstDone = new CountDownLatch(1), crewsRan = new CountDownLatch(1), gone = new CountDownLatch(1);
            AtomicInteger firstCalls = new AtomicInteger();
            AtomicReference<Jobs> ref = new AtomicReference<>();
            AtomicReference<String> first = new AtomicReference<>();
            List<String> stateOfFirstWhenSecondStarted = new CopyOnWriteArrayList<>();
            Jobs jobs = new Jobs(store, (j, d) -> {
                String id = j.path("job_id").asText();
                if ("crews".equals(j.path("kind").asText())) { crewsRan.countDown(); return "the night's tasks ran"; }
                if (j.path("args").path("question").asText().startsWith("second")) stateOfFirstWhenSecondStarted.add(ref.get().get(first.get()).path("state").asText());
                return ModelWait.within(ref.get().waitFor(j), () -> {
                    try (Checkpoint cp = Checkpoint.open(store, id, "research", "b")) {
                        DriveClient c = new DriveClient(m.url(), "stand-in");
                        if (cp.get("step1") == null) { cp.put("step1", M.getNodeFactory().textNode(c.chat(hello(), null, 20).path("content").asText())); if (id.equals(first.get())) firstCalls.incrementAndGet(); }
                        cp.position(M.createObjectNode().put("turn", 1), "turn 1");
                        firstDone.countDown();
                        try { gone.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return "done: " + cp.get("step1").asText() + " then " + c.chat(hello(), null, 20).path("content").asText();
                    }
                });
            }, List.of(m.url()), 1);
            ref.set(jobs);
            jobs.start();
            try {
                String a = jobs.submit("research", "person", ask("first question"));
                first.set(a);
                assertTrue(firstDone.await(10, TimeUnit.SECONDS));
                m.mode(ModelStandIn.Mode.GONE);
                gone.countDown();
                String night = jobs.submit("crews", "", M.createObjectNode());
                assertTrue(crewsRan.await(20, TimeUnit.SECONDS), "the run left its worker, and the housekeeping, which needs no model, ran");
                until(jobs, night, "done");
                ObjectNode parked = jobs.get(a);
                assertEquals("queued", parked.path("state").asText(), "it waits in line");
                assertTrue(parked.path("model_away").isObject(), parked.toString());
                JsonNode last = parked.path("interruptions").get(parked.path("interruptions").size() - 1);
                assertEquals(Jobs.MODEL, last.path("why").asText());
                ObjectNode v = Jobs.view(parked);
                assertTrue(v.path("waiting_for_model").path("said").asText().startsWith("waiting for the model since "), v.toString());
                assertEquals("Waits in line for its model; it goes on from turn 1 when the model answers.", v.path("resumed").asText());
                assertTrue(Files.isDirectory(Checkpoint.dir(store, a)), "its kept work is kept");
                // the model comes back just as the parked run has gone behind the run filed after it: that one is taken first, and must let it go first
                AtomicBoolean filed = new AtomicBoolean();
                CountDownLatch back = new CountDownLatch(1);
                Jobs.DEFERRED = (id, why) -> { if (id.equals(a) && filed.get() && back.getCount() > 0) { m.mode(ModelStandIn.Mode.UP); back.countDown(); } };
                String b = jobs.submit("research", "person", ask("second question, filed while the first waits"));
                filed.set(true);
                assertTrue(back.await(10, TimeUnit.SECONDS), "the parked run was looked at again with the second behind it");
                until(jobs, a, "done");
                until(jobs, b, "done");
                ObjectNode done = jobs.get(a);
                assertEquals("done: an answer then an answer", done.path("result").asText());
                assertEquals(1, firstCalls.get(), "the step it had made was given back from its kept work, not asked again");
                assertTrue(done.path("model_waited_ms").asLong() > 0);
                assertEquals(List.of("done"), stateOfFirstWhenSecondStarted, "the parked run went on first, before the run filed after it");
                assertTrue(Jobs.view(done).path("resumed").asText().startsWith("Resumed after its model answered again"), Jobs.view(done).toString());
            } finally { jobs.stop(); }
        }
    }

    @Test
    void aPersonStopsARunThatWaitsWhereItIsOrInLine(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        try (ModelStandIn m = new ModelStandIn()) {
            Jobs.PROBE = d -> m.mode() == ModelStandIn.Mode.UP;
            AtomicReference<Jobs> ref = new AtomicReference<>();
            Jobs jobs = new Jobs(store, (j, d) -> ModelWait.within(ref.get().waitFor(j), () -> new DriveClient(m.url(), "stand-in").chat(hello(), null, 20).path("content").asText()), List.of(m.url()), 1);
            ref.set(jobs);
            m.mode(ModelStandIn.Mode.GONE);
            Jobs.PROBE = d -> true;   // the look says it answers; the calls find it gone
            jobs.start();
            try {
                String id = jobs.submit("research", "person", ask("a question"));
                assertTrue(m.missedAtLeast(4));
                assertEquals("stopping", jobs.stop(id, "the person"));
                until(jobs, id, "stopped");
                assertFalse(jobs.get(id).has("model_away"));
                assertTrue(jobs.get(id).path("result").asText().startsWith("stopped by the person"), jobs.get(id).toString());
                // one that waits in line: stopped at once, and said so (on a line of its own that never starts, so the record is the test's)
                Jobs idle = new Jobs(store, x -> { throw new IllegalStateException("must not run"); });
                String pid = idle.submit("translate", "person", M.createObjectNode().put("report", "I-1"));
                ObjectNode rec = idle.get(pid); rec.putObject("model_away").put("since", "2026-11-27T21:38:00Z").put("drive", m.url());
                Files.writeString(idle.activeDir().resolve(pid + ".json"), M.writeValueAsString(rec));
                assertEquals("stopped", idle.stop(pid, "the person"));
                assertEquals("stopped by the person while it waited for its model", idle.get(pid).path("result").asText());
            } finally { jobs.stop(); }
        }
    }

    @Test
    void aServiceRestartedWhileRunsWaitBringsThemBackWaitingAndTheyGoOnWhenTheModelAnswers(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        Jobs before = new Jobs(store, j -> { throw new IllegalStateException("must not run"); });
        // one waited where it was when the service stopped; one waited in line, parked
        String inPlace = before.submit("research", "person", ask("waited where it was"));
        ObjectNode r1 = before.get(inPlace); r1.put("state", "running"); r1.put("started_at", "2026-11-27T21:00:00Z"); r1.put("drive", "http://127.0.0.1:9");
        r1.putObject("model_away").put("since", "2026-11-27T21:38:00Z").put("drive", "http://127.0.0.1:9");
        Files.writeString(before.activeDir().resolve(inPlace + ".json"), M.writeValueAsString(r1));
        Files.writeString(before.awayMarker(inPlace), "{}");   // it had begun to park when the service went
        Checkpoint cp = Checkpoint.open(store, inPlace, "research", "b"); cp.put("turn", M.getNodeFactory().textNode("kept")); cp.position(M.createObjectNode(), "turn 14"); cp.close();
        String inLine = before.submit("research", "person", ask("waited in line"));
        ObjectNode r2 = before.get(inLine); r2.put("drive", "http://127.0.0.1:9"); r2.putObject("model_away").put("since", "2026-11-27T21:40:00Z").put("drive", "http://127.0.0.1:9");
        r2.putArray("interruptions").addObject().put("why", Jobs.MODEL).put("said", "").put("seq", -1);
        Files.writeString(before.activeDir().resolve(inLine + ".json"), M.writeValueAsString(r2));
        before.stopping(Jobs.RESTART, null);
        AtomicReference<String> up = new AtomicReference<>("no");
        Jobs.PROBE = d -> "yes".equals(up.get());
        List<String> kept = new CopyOnWriteArrayList<>();
        Jobs jobs = new Jobs(store, (j, d) -> {
            try (Checkpoint c = Checkpoint.open(store, j.path("job_id").asText(), "research", "b")) { kept.add(j.path("job_id").asText() + ":" + (c.get("turn") == null ? "" : c.get("turn").asText())); }
            return "went on";
        }, List.of("http://127.0.0.1:9"), 1);
        jobs.start();
        try {
            CountDownLatch looked = new CountDownLatch(4);
            Jobs.DEFERRED = (id, why) -> { if ("model".equals(why)) looked.countDown(); };
            assertTrue(looked.await(10, TimeUnit.SECONDS), "both are held for their model");
            for (String id : List.of(inPlace, inLine)) {
                ObjectNode j = jobs.get(id);
                assertEquals("queued", j.path("state").asText(), id + " is back in line");
                assertTrue(j.path("model_away").isObject(), id + " still waits for its model: " + j);
            }
            assertFalse(Files.exists(jobs.awayMarker(inPlace)), "the park the last service began does not stop the resumed run");
            assertEquals("2 runs wait for the model since " + Jobs.sinceSaid(Instant.parse("2026-11-27T21:38:00Z").toEpochMilli()) + "; they go on when the model answers.", Jobs.waitingSaid(store, Chrome.ENGLISH));
            up.set("yes");
            until(jobs, inPlace, "done");
            until(jobs, inLine, "done");
            assertTrue(kept.contains(inPlace + ":kept"), "it went on from its kept work: " + kept);
        } finally { jobs.stop(); }
    }

    /** A job that asks question after question, as a translation does, each given up when no answer comes; the latch falls when its run has ended. */
    static Jobs.Runner askingOn(AtomicReference<Jobs> ref, String url, CountDownLatch ended) {
        return (j, d) -> {
            try {
                return ModelWait.within(ref.get().waitFor(j), () -> {
                    DriveClient c = new DriveClient(url, "stand-in");
                    for (int i = 0; i < 20; i++) if (!c.classify(hello(), 20).isEmpty()) return "answered";
                    return "no answer came";
                });
            } finally { ended.countDown(); }
        };
    }

    static void untilWaiting(Jobs jobs, String id) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!jobs.get(id).path("model_away").isObject() && System.currentTimeMillis() < end) Thread.sleep(10);
        assertTrue(jobs.get(id).path("model_away").isObject(), "it waits for its model: " + jobs.get(id));
    }

    @Test
    void aRunThatWaitsEndsWhenItsServiceStopsAndItsRecordStaysForTheNextStart(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        try (ModelStandIn m = new ModelStandIn()) {
            m.mode(ModelStandIn.Mode.GONE);
            Jobs.PROBE = d -> true;
            CountDownLatch ended = new CountDownLatch(1);
            AtomicReference<Jobs> ref = new AtomicReference<>();
            Jobs jobs = new Jobs(store, askingOn(ref, m.url(), ended), List.of(m.url()), 1);
            ref.set(jobs);
            jobs.start();
            String id = jobs.submit(Translation.JOB_KIND, "person", M.createObjectNode().put("title", "a document"));
            untilWaiting(jobs, id);
            jobs.stop();   // as a service that stops, or a test that closes its library: every question after this one fails at once, as before 0.8.5
            assertTrue(ended.await(10, TimeUnit.SECONDS), "the run ended with its service, and let go of what it held");
            assertTrue(jobs.quiet(), "no thread of the line lives on");
            assertEquals("running", jobs.get(id).path("state").asText(), "its record stays as it was, for the next start: " + jobs.get(id));
            assertTrue(jobs.get(id).path("model_away").isObject(), "and it comes back waiting");
        }
    }

    @Test
    void aRunThatWaitsEndsWhenItsLibraryIsGoneUnderIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = store(tmp);
        try (ModelStandIn m = new ModelStandIn()) {
            m.mode(ModelStandIn.Mode.GONE);
            Jobs.PROBE = d -> true;
            CountDownLatch ended = new CountDownLatch(1);
            AtomicReference<Jobs> ref = new AtomicReference<>();
            Jobs jobs = new Jobs(store, askingOn(ref, m.url(), ended), List.of(m.url()), 1);
            ref.set(jobs);
            jobs.start();
            try {
                String id = jobs.submit(Translation.JOB_KIND, "person", M.createObjectNode().put("title", "a document"));
                untilWaiting(jobs, id);
                Files.delete(jobs.activeDir().resolve(id + ".json"));   // a test's library removed, the folder taken away: nothing is left for the wait to be for
                assertTrue(ended.await(10, TimeUnit.SECONDS), "the run ended: its record is gone");
            } finally { jobs.stop(); }
        }
    }

    @Test
    void twoRunsInLineWithTheModelDownDoNotAskTheServerOverAndOver(@TempDir Path tmp) throws Exception {
        Jobs.PROBE_KEPT_MS = 15_000;   // as the service has it
        LibraryStore store = store(tmp);
        AtomicInteger looks = new AtomicInteger();
        Jobs.PROBE = d -> { looks.incrementAndGet(); return false; };
        CountDownLatch passes = new CountDownLatch(20);
        Jobs.DEFERRED = (id, why) -> { if ("model".equals(why)) passes.countDown(); };
        Jobs jobs = new Jobs(store, (j, d) -> { throw new IllegalStateException("must not run: no model answers"); }, List.of("http://127.0.0.1:9"), 1);
        jobs.start();
        try {
            jobs.submit("research", "person", ask("one"));
            jobs.submit("research", "person", ask("two"));
            assertTrue(passes.await(20, TimeUnit.SECONDS), "the worker went over the line twenty times");
            assertTrue(looks.get() <= 2, "the server was asked " + looks.get() + " times in twenty passes over the line");
        } finally { jobs.stop(); }
    }
}
