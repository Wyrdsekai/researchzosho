package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;

import java.net.ConnectException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in model availability fallback chains: sticky switch on provider availability errors (5xx, 429,
 * connection/timeout, NotServed), never on deterministic errors (Declined, Stopping, Gated, 401/403/400,
 * context overflow), dynamic contextWindow/model after switch, cycle/missing-key/cap skipping, and
 * ModelEntries persistence/validation.
 */
class FallbackDriveTest {
    private static final ObjectMapper M = new ObjectMapper();
    private String realHome;

    @BeforeEach void isolate(@TempDir Path tmp) {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        Config.invalidate();
    }

    @AfterEach void restore() {
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    private static ObjectNode okReply(String text) {
        ObjectNode m = M.createObjectNode();
        m.put("role", "assistant");
        m.put("content", text);
        return m;
    }

    private static Researcher.Drive fakeDrive(String model, int ctx, AtomicInteger calls, Function<Integer, ObjectNode> onChat) {
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                return onChat.apply(calls.incrementAndGet());
            }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                ObjectNode r = onChat.apply(calls.incrementAndGet());
                return r.path("content").asText("");
            }
            @Override public int contextWindow() { return ctx; }
            @Override public String model() { return model; }
        };
    }

    @Test
    void switchesStickilyOnAvailabilityFailureAndUpdatesContextWindowAndModel() {
        ModelEntries.Entry primary = new ModelEntries.Entry("primary", "http://127.0.0.1:8080", "model-big", null, "", 0, "", "", null, List.of("backup"));
        ModelEntries.Entry backup = new ModelEntries.Entry("backup", "http://127.0.0.1:8081", "model-small", null, "", 0, "", "", null, List.of());

        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        List<FallbackDrive.Switch> noted = new ArrayList<>();

        FallbackDrive fd = new FallbackDrive(List.of(
                new FallbackDrive.Seat(primary, () -> fakeDrive("model-big", 128_000, primaryCalls, n -> {
                    throw new RuntimeException(new DriveClient.ErrorStatus(503, "Service Unavailable"));
                })),
                new FallbackDrive.Seat(backup, () -> fakeDrive("model-small", 32_000, backupCalls, n -> okReply("from-backup-" + n)))
        ), null, noted::add);

        assertEquals(128_000, fd.contextWindow());
        assertEquals("model-big", fd.model());

        ObjectNode first = fd.chat(M.createArrayNode(), M.createArrayNode(), 4000, "auto");
        assertEquals("from-backup-1", first.path("content").asText());
        assertEquals(1, primaryCalls.get());
        assertEquals(1, backupCalls.get());
        assertEquals(32_000, fd.contextWindow(), "context window must update dynamically to the fallback model");
        assertEquals("model-small", fd.model());
        assertEquals(1, noted.size());
        assertTrue(noted.get(0).summary().contains("primary (model-big)") && noted.get(0).summary().contains("backup (model-small)"), noted.get(0).summary());

        // Subsequent calls stick to backup and do not retry failed primary
        ObjectNode second = fd.chat(M.createArrayNode(), M.createArrayNode(), 4000, "auto");
        assertEquals("from-backup-2", second.path("content").asText());
        assertEquals(1, primaryCalls.get(), "failover must be sticky within the run");
        assertEquals(2, backupCalls.get());
    }

    @Test
    void neverSwitchesOnDeterministicFailures() {
        assertFalse(FallbackDrive.isAvailabilityFailure(new Declined("m", "nope", Declined.How.values()[0])));
        assertFalse(FallbackDrive.isAvailabilityFailure(new Stopping.Requested()));
        assertFalse(FallbackDrive.isAvailabilityFailure(new Gated.Refused("cap reached")));
        assertFalse(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(401, "Unauthorized")));
        assertFalse(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(403, "Forbidden")));
        assertFalse(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(400, "Bad Request")));
        assertFalse(FallbackDrive.isAvailabilityFailure(new RuntimeException("maximum context length exceeded: 40000 > 32768")));

        assertTrue(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(500, "Internal Server Error")));
        assertTrue(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(502, "Bad Gateway")));
        assertTrue(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(503, "Service Unavailable")));
        assertTrue(FallbackDrive.isAvailabilityFailure(new DriveClient.ErrorStatus(429, "Too Many Requests")));
        assertTrue(FallbackDrive.isAvailabilityFailure(new DriveClient.NotServed("model-x not served")));
        assertTrue(FallbackDrive.isAvailabilityFailure(new RuntimeException(new ConnectException("Connection refused"))));

        ModelEntries.Entry primary = new ModelEntries.Entry("primary", "http://127.0.0.1:8080", "m1", null, "", 0, "", "", null, List.of("backup"));
        ModelEntries.Entry backup = new ModelEntries.Entry("backup", "http://127.0.0.1:8081", "m2", null, "", 0, "", "", null, List.of());
        AtomicInteger backupCalls = new AtomicInteger();
        FallbackDrive fd = new FallbackDrive(List.of(
                new FallbackDrive.Seat(primary, () -> fakeDrive("m1", 64_000, new AtomicInteger(), n -> {
                    throw new RuntimeException(new DriveClient.ErrorStatus(401, "Unauthorized"));
                })),
                new FallbackDrive.Seat(backup, () -> fakeDrive("m2", 64_000, backupCalls, n -> okReply("should-not-run")))
        ), null, null);

        assertThrows(RuntimeException.class, () -> fd.chat(M.createArrayNode(), M.createArrayNode(), 1000, "auto"));
        assertEquals(0, backupCalls.get(), "401 auth error must never trigger failover");
        assertTrue(fd.switches().isEmpty());
    }

    @Test
    void wrapIsOptInOnlyAndSkipsCyclesAndUnusableFallbacks(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        Config.set("RESEARCHZOSHO_MODEL", "local-main");

        // No fallbacks configured -> wrap returns primary directly (not FallbackDrive)
        ModelEntries.Entry plain = ModelEntries.put("plain", "http://127.0.0.1:8080", "m0", null, null, null, null);
        Researcher.Drive direct = FallbackDrive.wrap(plain, store, e -> fakeDrive(e.model(), 32_000, new AtomicInteger(), n -> okReply("ok")), null);
        assertFalse(direct instanceof FallbackDrive, "opt-in only: entry without fallbacks must not be wrapped");

        // Hosted fallback without key is skipped; local fallback succeeds
        ModelEntries.put("hosted-nokey", "openrouter", "openai/gpt-6", null, null, null, null);
        ModelEntries.put("local-fb", "http://127.0.0.1:8082", "m-local-fb", null, null, null, null);
        ModelEntries.Entry withFb = ModelEntries.put("main", "http://127.0.0.1:8080", "m-main", null, null, null, null, null, null, "hosted-nokey,local-fb,local-fb,missing");

        List<FallbackDrive.Seat> resolved = FallbackDrive.resolveChain(withFb, store, e -> fakeDrive(e.model(), 32_000, new AtomicInteger(), n -> okReply(e.name())));
        assertEquals(List.of("main", "local-fb"), resolved.stream().map(s -> s.entry().name()).toList());
    }

    @Test
    void modelEntriesPersistsValidatesAndClearsFallbacks() throws Exception {
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        Config.set("RESEARCHZOSHO_MODEL", "local-main");
        ModelEntries.put("fb1", "http://127.0.0.1:8081", "m-fb1", null, null, null, null);
        ModelEntries.put("fb2", "http://127.0.0.1:8082", "m-fb2", null, null, null, null);

        ModelEntries.Entry e = ModelEntries.put("primary", "http://127.0.0.1:8080", "m-primary", null, null, null, null, null, null, "fb1, fb2, fb1");
        assertEquals(List.of("fb1", "fb2"), e.fallbacks());
        assertTrue(e.line().contains("fallbacks fb1, fb2"), e.line());

        // Reload from Config
        Config.invalidate();
        assertEquals(List.of("fb1", "fb2"), ModelEntries.get("primary").fallbacks());

        // Protocol JSON includes fallbacks
        ArrayNode listed = ModelEntries.list(M);
        boolean sawPrimary = false;
        for (var node : listed) {
            if ("primary".equals(node.path("name").asText())) {
                sawPrimary = true;
                assertEquals(2, node.path("fallbacks").size());
                assertEquals("fb1", node.path("fallbacks").get(0).asText());
                assertEquals("fb2", node.path("fallbacks").get(1).asText());
            }
        }
        assertTrue(sawPrimary);

        // Validation rejects self-fallback and invalid entry names
        assertThrows(IllegalArgumentException.class, () -> ModelEntries.put("primary", null, null, null, null, null, null, null, null, "primary"));
        assertThrows(IllegalArgumentException.class, () -> ModelEntries.put("primary", null, null, null, null, null, null, null, null, "bad name!"));

        // "none" clears fallbacks
        ModelEntries.Entry cleared = ModelEntries.put("primary", null, null, null, null, null, null, null, null, "none");
        assertTrue(cleared.fallbacks().isEmpty());
        assertFalse(cleared.line().contains("fallbacks"));
    }
}
