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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A run that failed or was stopped is taken up again where it stopped (0.8.5): against a stand-in model server that refuses the key, the run
 * ends with the reason in plain words and keeps its work for thirty days; once the key is put right it is taken up again through the
 * library's own job op and goes on from its kept work, nothing asked twice. A stopped run is taken up again when its id is named, and says
 * so; a run that ended done is not; a run whose work was not kept, or of a kind that keeps none, begins again and says so; kept work whose
 * days are over goes; a career search that waits for its model when the service restarts comes back waiting and begins again.
 */
class RecoverResumeTest {
    static final ObjectMapper M = new ObjectMapper();
    private long[] pace;
    private long kept, look;
    private Predicate<String> probe;

    @BeforeEach void quick() { pace = ModelWait.PACE_MS; kept = Jobs.PROBE_KEPT_MS; look = Jobs.MODEL_LOOK_MS; probe = Jobs.PROBE; ModelWait.PACE_MS = new long[]{20}; Jobs.PROBE_KEPT_MS = 0; Jobs.MODEL_LOOK_MS = 20; }
    @AfterEach void asItWas() { ModelWait.PACE_MS = pace; Jobs.PROBE_KEPT_MS = kept; Jobs.MODEL_LOOK_MS = look; Jobs.PROBE = probe; }

    static ArrayNode hello() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "hello"); return m; }

    static void until(Jobs jobs, String id, String state) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < end) { ObjectNode j = jobs.get(id); if (j != null && state.equals(j.path("state").asText())) return; Thread.sleep(10); }
        fail(id + " did not come to " + state + ": " + jobs.get(id));
    }

    /** A job's kept work goes just after its record says done, so a look right then can still find it: it is gone within ten seconds. */
    static void gone(Path dir, String why) throws Exception {
        for (long end = System.currentTimeMillis() + 10_000; Files.exists(dir) && System.currentTimeMillis() < end; ) Thread.sleep(10);
        assertFalse(Files.exists(dir), why);
    }

    /** A finished run written as the ledger keeps one, with its kept work saying where it stood; {@code keptUntil} null for a run of an earlier version. */
    static String finished(LibraryStore store, String kind, String state, String result, Instant keptUntil, String said) throws Exception {
        Jobs idle = new Jobs(store, x -> { throw new IllegalStateException("must not run"); });
        String id = idle.submit(kind, "person", M.createObjectNode().put("question", "a question of " + kind));
        Files.delete(idle.activeDir().resolve(id + ".json"));
        ObjectNode j = M.createObjectNode().put("job_id", id).put("kind", kind).put("patron", "person").put("state", state).put("result", result).put("is_error", "failed".equals(state))
                .put("queued_at", "2026-11-27T21:00:00Z").put("started_at", "2026-11-27T21:00:05Z").put("ended_at", "2026-11-27T21:44:00Z").put("restarted", 0);
        j.putObject("args").put("question", "a question of " + kind);
        if (keptUntil != null) j.put("kept_until", keptUntil.toString());
        Path month = idle.dir().resolve("done").resolve("2026-11");
        Files.createDirectories(month);
        Files.writeString(month.resolve(id + ".json"), M.writeValueAsString(j));
        if (said != null) { Checkpoint cp = Checkpoint.open(store, id, kind, "b"); cp.put("m|run|0", M.createObjectNode().put("fp", "x")); cp.position(M.createObjectNode(), said); cp.close(); }
        return id;
    }

    @Test
    void aRunWhoseKeyWasRefusedEndsWithTheReasonKeepsItsWorkAndGoesOnFromItOnceTheKeyIsPutRight(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        try (ModelStandIn m = new ModelStandIn()) {
            Jobs.PROBE = d -> m.mode() != ModelStandIn.Mode.GONE;
            CountDownLatch firstDone = new CountDownLatch(1), refused = new CountDownLatch(1);
            AtomicInteger firstCalls = new AtomicInteger();
            AtomicReference<Jobs> ref = new AtomicReference<>();
            Jobs jobs = new Jobs(store, (j, d) -> ModelWait.within(ref.get().waitFor(j), () -> {
                try (Checkpoint cp = Checkpoint.open(store, j.path("job_id").asText(), "research", "b")) {
                    DriveClient c = new DriveClient(m.url(), "stand-in");
                    if (cp.get("step1") == null) { cp.put("step1", M.getNodeFactory().textNode(c.chat(hello(), null, 20).path("content").asText())); firstCalls.incrementAndGet(); }
                    cp.position(M.createObjectNode().put("turn", 1), "turn 1");
                    firstDone.countDown();
                    try { refused.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                    return "done: " + cp.get("step1").asText() + " then " + c.chat(hello(), null, 20).path("content").asText();
                }
            }), List.of(m.url()), 1);
            ref.set(jobs);
            jobs.start();
            try {
                String id = jobs.submit("research", "person", M.createObjectNode().put("question", "How were the gears cut?"));
                assertTrue(firstDone.await(10, TimeUnit.SECONDS));
                m.mode(ModelStandIn.Mode.REFUSES_KEY);
                refused.countDown();
                until(jobs, id, "failed");
                ObjectNode failed = jobs.get(id);
                assertFalse(failed.has("model_away"), "a refused key is an answer, not an outage: it did not wait");
                assertTrue(Instant.parse(failed.path("kept_until").asText()).isAfter(Instant.now().plus(Duration.ofDays(29))), "its work is kept thirty days: " + failed);
                assertTrue(Files.isDirectory(Checkpoint.dir(store, id)), "its kept work is on disk");
                ObjectNode v = Jobs.view(failed);
                assertEquals("The model's server refused the key.", v.path("take_up").path("reason").asText());
                assertTrue(LibrarianCli.jobRow(v).contains("can be resumed until ") && LibrarianCli.jobRow(v).contains("researchzosho jobs " + id + " --resume"), LibrarianCli.jobRow(v));
                String line = Jobs.takeUpLine(store, failed);
                assertEquals(line, Jobs.takeUpLine(store, v), "a run's view says the same line as its record: the terminal reads the view");
                assertTrue(line.startsWith("The model's server refused the key. It kept its work up to turn 1") && line.contains("Once that is put right, researchzosho jobs " + id + " --resume resumes it, until "), line);
                assertTrue(Pages.takeUpButton(v).contains("name=\"op\" value=\"take_up\"") && Pages.takeUpButton(v).contains(id), "the Runs page offers the button on a failed run");
                // the key put right: taken up again through the library's own job op, as the terminal, the page, the chat, MCP and HTTP send it
                m.mode(ModelStandIn.Mode.UP);
                ObjectNode r = new LibraryProtocol(store).job(M.createObjectNode().put("op", "take_up").put("job_id", id));
                assertEquals("queued", r.path("state").asText());
                assertTrue(r.path("said").asText().startsWith("Resuming " + id + ": it failed on ") && r.path("said").asText().contains("; it goes on from turn 1."), r.toString());
                jobs.pickUp();
                until(jobs, id, "done");
                ObjectNode done = jobs.get(id);
                assertEquals("done: an answer then an answer", done.path("result").asText());
                assertEquals(1, firstCalls.get(), "what it had done was given back from its kept work, not asked again");
                assertEquals("Resumed after it failed, at turn 1.", Jobs.view(done).path("resumed").asText());
                assertFalse(done.has("kept_until"), "a run that ended done keeps nothing");
                gone(Checkpoint.dir(store, id), "and its kept work goes");
            } finally { jobs.stop(); }
        }
    }

    @Test
    void aStoppedRunIsTakenUpWhenItsIdIsNamedADoneOneIsNotAndARunWithNoKeptWorkBeginsAgain(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Instant until = Instant.now().plus(Duration.ofDays(20));
        String stopped = finished(store, "research", "stopped", "stopped by the person", until, "turn 14");
        String done = finished(store, "research", "done", "investigation I-1", null, null);
        String older = finished(store, "research", "failed", "job error: no model server is answering at http://127.0.0.1:9", null, null);
        String career = finished(store, "career-search", "failed", "job error: the search could not be read", until, null);
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode s = p.job(M.createObjectNode().put("op", "take_up").put("job_id", stopped));
        assertTrue(s.path("said").asText().startsWith("You stopped " + stopped + " on ") && s.path("said").asText().contains("; resuming it from turn 14."), s.toString());
        Jobs jobs = new Jobs(store, x -> "");
        ObjectNode back = jobs.get(stopped);
        assertEquals("queued", back.path("state").asText());
        assertTrue(Files.exists(jobs.activeDir().resolve(stopped + ".json")), "in line again");
        assertFalse(back.has("result") || back.has("ended_at") || back.has("kept_until"), back.toString());
        JsonNode last = back.path("interruptions").get(back.path("interruptions").size() - 1);
        assertEquals(Jobs.RESUME, last.path("why").asText()); assertEquals("stopped", last.path("from").asText());
        assertEquals("Resumes after it was stopped, at turn 14.", Jobs.view(back).path("resumed").asText());
        ObjectNode old = p.job(M.createObjectNode().put("op", "resume").put("job_id", older));   // the old op keeps its meaning, and says what resumes a run that ended
        assertTrue(old.path("said").asText().contains("op=take_up resumes it") && old.has("paused"), old.toString());
        ProtocolError e = assertThrows(ProtocolError.class, () -> p.job(M.createObjectNode().put("op", "take_up").put("job_id", done)));
        assertTrue(e.getMessage().contains("ended done"), e.getMessage());
        ObjectNode o = p.job(M.createObjectNode().put("op", "take_up").put("job_id", older));
        assertTrue(o.path("begins_again").asBoolean() && o.path("said").asText().contains("from the start, with the same ask: its work was not kept"), o.toString());
        ObjectNode c = p.job(M.createObjectNode().put("op", "take_up").put("job_id", career));
        assertTrue(c.path("said").asText().contains("this kind of job begins again"), c.toString());
        assertThrows(ProtocolError.class, () -> p.job(M.createObjectNode().put("op", "take_up").put("job_id", stopped)), "in line already: nothing to take up");
    }

    @Test
    void keptWorkIsSaidByItsWeightAndGoesWhenItsDaysAreOver(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String keeps = finished(store, "research", "failed", "job error: drive HTTP 401: Invalid API key", Instant.now().plus(Duration.ofDays(3)), "turn 9");
        String over = finished(store, "research", "failed", "job error: drive HTTP 401: Invalid API key", Instant.now().minus(Duration.ofDays(1)), "turn 2");
        assertEquals("", Jobs.keptSaid(store, Chrome.ENGLISH), "a few kilobytes: not worth a line in the status");
        long bound = Jobs.KEPT_SAY_BYTES;
        Jobs.KEPT_SAY_BYTES = 1;
        try {
            String said = Jobs.keptSaid(store, Chrome.ENGLISH);
            assertTrue(said.startsWith("The work of a run that failed or was stopped is kept, ") && said.contains("so it can be resumed until "), said);
        } finally { Jobs.KEPT_SAY_BYTES = bound; }
        Jobs jobs = new Jobs(store, x -> "");
        assertTrue(jobs.keepsWork(keeps));
        assertFalse(jobs.keepsWork(over), "its days are over");
        Checkpoint.sweep(store, jobs::keepsWork);
        assertTrue(Files.isDirectory(Checkpoint.dir(store, keeps)));
        assertFalse(Files.exists(Checkpoint.dir(store, over)), "its work went");
    }

    @Test
    void aCareerSearchThatWaitsForItsModelWhenTheServiceRestartsComesBackWaitingAndBeginsAgain(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        try (ModelStandIn m = new ModelStandIn()) {
            m.mode(ModelStandIn.Mode.GONE);
            Jobs.PROBE = d -> true;
            AtomicInteger starts = new AtomicInteger();
            AtomicReference<Jobs> ref = new AtomicReference<>();
            Jobs.Runner runner = (j, d) -> ModelWait.within(ref.get().waitFor(j), () -> { starts.incrementAndGet(); return new DriveClient(m.url(), "stand-in").chat(hello(), null, 20).path("content").asText(); });
            Jobs first = new Jobs(store, runner, List.of(m.url()), 1);
            ref.set(first);
            first.start();
            String id = first.submit("career-search", "person", M.createObjectNode().put("seeker", "a"));
            long end = System.currentTimeMillis() + 20_000;   // the record says it waits: what the wait wrote, not a count of requests (other looks reach the stand-in too)
            while (!first.get(id).path("model_away").isObject() && System.currentTimeMillis() < end) Thread.sleep(10);
            assertTrue(first.get(id).path("model_away").isObject(), "it waits where it is: a career search would begin again if it left its worker: " + first.get(id));
            assertEquals("running", first.get(id).path("state").asText());
            assertTrue(Jobs.beginsAgainOnUpdate(store, Chrome.ENGLISH).startsWith(id + " is a career search, a home search or a video search that is running or waiting: it begins again"), "said before an update is taken");
            assertTrue(Jobs.waitingSaid(store, Chrome.ENGLISH).contains("A career search, a home search or a video search that waits begins again if the service restarts meanwhile"), Jobs.waitingSaid(store, Chrome.ENGLISH) + " | " + first.get(id));
            first.giveUp("the service stops");   // as a service that ends: its record stays running, for the next start
            first.stop();
            m.mode(ModelStandIn.Mode.UP);
            Jobs next = new Jobs(store, runner, List.of(m.url()), 1);
            ref.set(next);
            next.start();
            try {
                until(next, id, "done");
                assertEquals(2, starts.get(), "it began again after the restart");
                JsonNode last = next.get(id).path("interruptions").get(0);
                assertNotEquals(Jobs.MODEL, last.path("why").asText(), "a stop of the service, not a park");
            } finally { next.stop(); }
        }
    }
}
