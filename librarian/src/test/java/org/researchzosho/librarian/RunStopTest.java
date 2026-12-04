package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.HangingServer;
import org.researchzosho.drive.PageGuard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A research run whose model took a request and never answers is stopped within seconds when a person asks for it (the owner's fourth run
 * of 2026-09-24 went on six hours after its stop). The run ends as stopped, says so, and the connection to the model server is closed.
 */
class RunStopTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String PROBE_ANSWER = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}";

    @Test
    void aStopEndsARunWhoseModelCallHangsWithinSeconds(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        Patrons.setDefault(store, Patrons.Level.write);
        // the probe that asks whether a model answers gets its answer; every request of the run itself hangs
        try (HangingServer model = new HangingServer(HangingServer.Mode.SILENT, r -> r.body().contains("\"max_tokens\":1,") || r.body().contains("\"max_tokens\":1}"), PROBE_ANSWER)) {
            LibrarianDaemon daemon = LibrarianDaemon.start(store, "127.0.0.1", 0, model.url(), "placeholder-model", -1);
            daemon.researcherFactory = d -> new Researcher(Researcher.drive(d, "placeholder-model"), new ResearcherTest.FakeTools(), null, 1);
            try {
                ObjectNode ask = M.createObjectNode();
                ask.put("question", "How were the placeholder gears cut?");
                ask.putArray("sub_questions").add("how were they cut?");
                String id = daemon.research(ask, Patrons.Patron.PERSON).path("job_id").asText();
                assertTrue(model.awaitHung(30), "the run sent its first request to the model");
                assertEquals("running", daemon.jobs().get(id).path("state").asText());
                long asked = System.currentTimeMillis();
                assertEquals("stopping", daemon.jobs().stop(id, "person"));
                JsonNode j = daemon.jobs().get(id);
                while (!"stopped".equals(j.path("state").asText()) && System.currentTimeMillis() - asked < 15_000) { Thread.sleep(50); j = daemon.jobs().get(id); }
                long took = System.currentTimeMillis() - asked;
                assertEquals("stopped", j.path("state").asText(), "the run ended as stopped: " + j);
                assertTrue(took < 5_000, "within seconds of the stop, while its model call hung: " + took + " ms");
                assertFalse(j.path("is_error").asBoolean(), "a stop is no failure");
                assertTrue(j.path("result").asText().startsWith("stopped by the person"), j.path("result").asText());
                assertTrue(j.path("result").asText().contains("nothing from this run was filed"), j.path("result").asText());
                assertTrue(model.awaitClosed(5), "the connection to the model server was closed");
                assertFalse(Files.exists(store.investigationsDir()) && Files.list(store.investigationsDir()).findAny().isPresent(), "a stopped run files nothing");
            } finally { daemon.stop(); }
        }
    }

    /**
     * The look for a guard on the run's own model server is never on the run's path (2026-12-03): here the model server stands for another
     * machine of the person's network, which is looked at, and it hangs on the look as on everything but the probe. The run is filed and
     * starts at once, its own call is the one that hangs, a stop ends it within seconds as before, and no guard is found.
     */
    @Test
    void aModelServerThatHangsOnTheGuardsLookStillStartsItsRunAndStopsIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        Patrons.setDefault(store, Patrons.Level.write);
        Predicate<String> another = GuardFound.ANOTHER_MACHINE;
        GuardFound.forget();
        try (HangingServer model = new HangingServer(HangingServer.Mode.SILENT, r -> r.body().contains("\"max_tokens\":1,") || r.body().contains("\"max_tokens\":1}"), PROBE_ANSWER)) {
            GuardFound.ANOTHER_MACHINE = b -> b.equals(model.url());
            LibrarianDaemon daemon = LibrarianDaemon.start(store, "127.0.0.1", 0, model.url(), "placeholder-model", -1);
            daemon.researcherFactory = d -> new Researcher(Researcher.drive(d, "placeholder-model"), new ResearcherTest.FakeTools(), null, 1);
            try {
                ObjectNode ask = M.createObjectNode();
                ask.put("question", "How were the placeholder gears cut?");
                ask.putArray("sub_questions").add("how were they cut?");
                long filed = System.currentTimeMillis();
                String id = daemon.research(ask, Patrons.Patron.PERSON).path("job_id").asText();
                // the run's own first requests: the reads of its model's window (/props, /api/show), then its call; the probes are answered,
                // and the look asks /v1/models alone (it asks /props only of a server that answered that)
                Predicate<HangingServer.Request> runsOwn = r -> r.line().startsWith("GET /props") || r.line().startsWith("POST /api/show") || (r.line().startsWith("POST ") && r.line().contains("/chat/completions"));
                while (model.hung.stream().noneMatch(runsOwn) && System.currentTimeMillis() - filed < 30_000) Thread.sleep(20);
                long started = System.currentTimeMillis() - filed;
                assertTrue(model.hung.stream().anyMatch(runsOwn), "the run sent its own requests to the model: " + model.seen);
                assertTrue(started < 2_500, "the run did not wait on the look, whose limit is 3 seconds: its own first request came " + started + " ms after the filing; asked: " + model.seen.stream().map(HangingServer.Request::line).toList());
                assertTrue(model.hung.stream().anyMatch(r -> r.line().startsWith("GET /v1/models")), "the look was made, against a server that hangs on it: " + model.seen);
                assertEquals("running", daemon.jobs().get(id).path("state").asText());
                long asked = System.currentTimeMillis();
                assertEquals("stopping", daemon.jobs().stop(id, "person"));
                JsonNode j = daemon.jobs().get(id);
                while (!"stopped".equals(j.path("state").asText()) && System.currentTimeMillis() - asked < 15_000) { Thread.sleep(50); j = daemon.jobs().get(id); }
                assertEquals("stopped", j.path("state").asText(), "the run ended as stopped: " + j);
                assertTrue(System.currentTimeMillis() - asked < 5_000, "within seconds of the stop");
                assertFalse(j.path("is_error").asBoolean(), "a stop is no failure: " + j.path("result").asText());
                assertTrue(j.path("result").asText().startsWith("stopped by the person"), j.path("result").asText());
                assertTrue(GuardFound.settle(Duration.ofSeconds(60)), "the look of the hung server ended, on its own bounds");
                assertNull(PageGuard.configured(model.url()), "a server that hangs on the look has no guard");
            } finally { daemon.stop(); }
        } finally { GuardFound.ANOTHER_MACHINE = another; GuardFound.forget(); }
    }

}
