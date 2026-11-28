package org.researchzosho.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.researchzosho.Stopping;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.openai.OpenAI;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A job's call to its model waits while the model's server is away and goes on when it answers (0.8.5), against a stand-in server that
 * drops every request and then answers again. What is away and what is an answer about the request; a call that is no job's fails at
 * once, as before; a stop ends the wait; a kind that keeps its work is parked once, however many of its threads wait; the window the
 * server said last stands while it is away. Waits are counted by the stand-in's dropped requests and by latches, never by time.
 */
class ModelWaitTest {
    static final ObjectMapper M = new ObjectMapper();
    private long[] pace;
    private long park;

    @BeforeEach void quick() { pace = ModelWait.PACE_MS; park = ModelWait.PARK_MS; ModelWait.PACE_MS = new long[]{20}; }
    @AfterEach void asItWas() { ModelWait.PACE_MS = pace; ModelWait.PARK_MS = park; }

    static ArrayNode hello() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "hello"); return m; }

    static ModelWait.Listener told(CountDownLatch waiting, CountDownLatch back, AtomicInteger parks) {
        return new ModelWait.Listener() {
            @Override public void waiting(long since, String drive, String seen) { if (waiting != null) waiting.countDown(); }
            @Override public void back(long ms) { if (back != null) back.countDown(); }
            @Override public void park(long since, String drive, String seen) { if (parks != null) parks.incrementAndGet(); }
        };
    }

    @Test
    void anOutageIsToldApartFromAnAnswerAboutTheRequest() {
        assertNotNull(ModelWait.away(new DriveClient.Unreachable("no model server is answering at http://127.0.0.1:1")));
        assertNotNull(ModelWait.away(new IllegalStateException("drive HTTP 503: {\"error\":{\"message\":\"Loading model\"}}")));
        assertNotNull(ModelWait.away(new RuntimeException("chat() failed against x", new Stopping.LostRequest("the model server is no longer working on the request"))));
        assertNotNull(ModelWait.away(new RuntimeException("chat() failed against x", new DriveClient.ErrorStatus(502, "bad gateway"))));
        assertNotNull(ModelWait.away(new IllegalStateException("drive HTTP 429: slow down")), "too many requests, after the client's own waits");
        assertNotNull(ModelWait.away(new IllegalStateException("x", new Anthropic.Refused(529, "Anthropic HTTP 529 after five tries: overloaded"))));
        assertNotNull(ModelWait.away(new IllegalStateException("x", new OpenAI.Refused(429, "OpenAI rate limit, still after six waits: slow down"))));
        assertNull(ModelWait.away(new IllegalStateException("drive HTTP 429: {\"error\":{\"code\":\"insufficient_quota\"}}")), "no credit: waiting does not bring it back");
        assertNull(ModelWait.away(new IllegalStateException("x", new OpenAI.Refused(429, "OpenAI: insufficient_quota"))));
        assertNull(ModelWait.away(new IllegalStateException("x", new Anthropic.Refused(429, "Anthropic: the organisation's monthly spend cap is reached"))));
        assertNull(ModelWait.away(new IllegalStateException("x", new Anthropic.Refused(401, "Anthropic needs a key"))), "a key refused");
        assertNull(ModelWait.away(new RuntimeException("chat() failed against x", new DriveClient.ErrorStatus(404, "no such model"))), "an unknown model");
        assertNull(ModelWait.away(new IllegalStateException("drive HTTP 400: the request exceeds the available context size")), "a request too large");
        assertNull(ModelWait.away(new IllegalStateException("drive HTTP 402: payment required")));
        assertNull(ModelWait.away(new RuntimeException("chat() failed against x", new HttpTimeoutException("gave no answer within 300 seconds"))), "held until its limit");
        assertNull(ModelWait.away(new Stopping.Requested()), "a person's stop");
    }

    @Test
    void aJobsCallWaitsWhileTheServerIsGoneAndGoesOnWhenItAnswers() throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (ModelStandIn m = new ModelStandIn()) {
            DriveClient c = new DriveClient(m.url(), "stand-in");
            m.mode(ModelStandIn.Mode.GONE);
            assertThrows(RuntimeException.class, () -> c.chat(hello(), null, 50), "a call that is no job's fails at once, as before");
            CountDownLatch waiting = new CountDownLatch(1), back = new CountDownLatch(1);
            ModelWait.Job job = new ModelWait.Job("J-0001", false, () -> false, told(waiting, back, null));
            Future<ObjectNode> f = ex.submit(() -> ModelWait.within(job, () -> c.chat(hello(), null, 50)));
            assertTrue(waiting.await(10, TimeUnit.SECONDS), "the job was told it waits");
            assertTrue(m.missedAtLeast(4), "the server was looked at again while it was gone");
            assertTrue(job.since() > 0, "it waits now");
            m.mode(ModelStandIn.Mode.UP);
            assertEquals("an answer", f.get(10, TimeUnit.SECONDS).path("content").asText(), "the same call, made again when the server answered");
            assertTrue(back.await(10, TimeUnit.SECONDS), "the job was told its model answered");
            assertEquals(0, job.since());
            assertTrue(job.pausedMs() >= 20, "the time it waited is left out of its clock: " + job.pausedMs());
        } finally { ex.shutdownNow(); }
    }

    @Test
    void aJobsQuestionWaitsForItsModelToo() throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (ModelStandIn m = new ModelStandIn()) {
            DriveClient c = new DriveClient(m.url(), "stand-in");
            m.reply("yes");
            m.mode(ModelStandIn.Mode.GONE);   // a 503 the question already waits out itself, within its limit: the outage is a server that drops it
            ModelWait.Job job = new ModelWait.Job("J-0002", false, () -> false, null);
            Future<String> f = ex.submit(() -> ModelWait.within(job, () -> c.classify(hello(), 20)));
            assertTrue(m.missedAtLeast(4), "the server was looked at again while it was gone");
            m.mode(ModelStandIn.Mode.UP);
            assertEquals("yes", f.get(10, TimeUnit.SECONDS).strip());
        } finally { ex.shutdownNow(); }
    }

    @Test
    void aPersonsStopEndsTheWait() throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (ModelStandIn m = new ModelStandIn()) {
            DriveClient c = new DriveClient(m.url(), "stand-in");
            m.mode(ModelStandIn.Mode.GONE);
            AtomicBoolean stop = new AtomicBoolean();
            CountDownLatch waiting = new CountDownLatch(1);
            ModelWait.Job job = new ModelWait.Job("J-0003", true, stop::get, told(waiting, null, null));
            Future<ObjectNode> f = ex.submit(() -> ModelWait.within(job, () -> c.chat(hello(), null, 50)));
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
            stop.set(true);
            ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
            assertInstanceOf(Stopping.Requested.class, e.getCause());
            assertFalse(e.getCause() instanceof ModelWait.Parked, "a stop, not a park");
        } finally { ex.shutdownNow(); }
    }

    @Test
    void aKindThatKeepsItsWorkIsParkedOnceHoweverManyOfItsThreadsWait() throws Exception {
        ModelWait.PARK_MS = 100;
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try (ModelStandIn m = new ModelStandIn()) {
            DriveClient c = new DriveClient(m.url(), "stand-in");
            m.mode(ModelStandIn.Mode.GONE);
            AtomicInteger parks = new AtomicInteger();
            CountDownLatch waiting = new CountDownLatch(1);
            ModelWait.Job job = new ModelWait.Job("J-0004", true, () -> false, told(waiting, null, parks));
            Future<ObjectNode> a = ex.submit(() -> ModelWait.within(job, () -> c.chat(hello(), null, 50)));
            Future<ObjectNode> b = ex.submit(() -> ModelWait.within(job, () -> c.chat(hello(), null, 50)));
            for (Future<ObjectNode> f : List.of(a, b)) {
                ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
                assertInstanceOf(ModelWait.Parked.class, e.getCause(), "every thread of the job ends on the park");
            }
            assertEquals(1, parks.get(), "the job was parked once");
            assertTrue(job.parked());
        } finally { ex.shutdownNow(); }
    }

    @Test
    void theWindowTheServerSaidLastStandsWhileItIsAway() throws Exception {
        try (ModelStandIn m = new ModelStandIn()) {
            DriveClient c = new DriveClient(m.url(), "stand-in");
            assertEquals(16384, c.windowFromServer(), "said by the server's /props");
            m.mode(ModelStandIn.Mode.GONE);
            assertEquals(16384, c.windowFromServer(), "the server is away: the window it said last");
            DriveClient never = new DriveClient(m.url(), "a-model-it-never-served");
            RuntimeException e = assertThrows(RuntimeException.class, never::windowFromServer);
            assertInstanceOf(DriveClient.Unreachable.class, e);
            assertTrue(ModelWait.isAway(e), "no window known and no server: an outage, which a job waits out");
        }
    }
}
