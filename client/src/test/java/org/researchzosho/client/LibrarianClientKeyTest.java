package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.librarian.LibrarianDaemon;
import org.researchzosho.librarian.LibraryStore;
import org.researchzosho.librarian.Patrons;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The research call with a key of the caller's own, against the real daemon in-process: sent as the header, the same key with the same
 * question is the same run, and with another question it throws (since 0.8.8, decided 2026-12-10).
 */
class LibrarianClientKeyTest {
    @TempDir Path tmp;
    String homeWas;
    HttpServer model;
    LibrarianDaemon daemon;

    @BeforeEach void up() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        Config.provide(Map.of("RESEARCHZOSHO_RESEARCH_PAUSE", "on"));   // the runner holds: the runs filed here wait, and nothing more is asked of the model
        model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);   // a model server that answers the library's look at it
        model.createContext("/", x -> { x.getRequestBody().readAllBytes(); byte[] out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"no\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8); x.getResponseHeaders().set("Content-Type", "application/json"); x.sendResponseHeaders(200, out.length); x.getResponseBody().write(out); x.close(); });
        model.start();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Patrons.setDefault(store, Patrons.Level.write);
        daemon = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:" + model.getAddress().getPort(), "stand-in", -1);
    }

    @AfterEach void down() {
        if (daemon != null) daemon.stop();
        if (model != null) model.stop(0);
        Config.provide(Map.of());
        System.setProperty("user.home", homeWas);
        Config.invalidate();
    }

    @Test void theSameKeyAndQuestionAreTheSameRunAndAnotherQuestionThrows() {
        LibrarianClient lib = new LibrarianClient(URI.create(daemon.url()), null);
        JsonNode first = lib.research("When was the swing bridge over the dock last turned?", "broad", 0, 0, null, "both", null, null, "order-5521");
        String id = first.path("job_id").asText();
        assertTrue(id.startsWith("J-"), first.toString());
        assertFalse(first.path("already_filed").asBoolean(false));
        JsonNode again = lib.research("When was the swing bridge over the dock last turned?", "broad", 0, 0, null, "both", null, null, "order-5521");
        assertEquals(id, again.path("job_id").asText());
        assertTrue(again.path("already_filed").asBoolean(false), again.toString());
        LibraryException refused = assertThrows(LibraryException.class, () -> lib.research("swing bridge, the dock (sent again)", "broad", 0, 0, null, "both", null, null, "order-5521"));
        assertEquals("invalid_args", refused.code);
        assertEquals(400, refused.status);
        assertEquals("This key was used for another ask. Send a new key for a new ask.", refused.getMessage());
        JsonNode other = lib.research("When was the swing bridge over the dock last turned?", "broad", 0, 0, null, "both", null, null, null);
        assertEquals(id, other.path("job_id").asText(), "no key: the same words while the run waits are that run, as before");
        JsonNode fresh = lib.research("When was the swing bridge over the dock last turned?", "broad", 0, 0, null, "both", null, null, "order-5522");
        assertNotEquals(id, fresh.path("job_id").asText(), "another key is another run");
        assertFalse(fresh.path("already_filed").asBoolean(false));
    }
}
