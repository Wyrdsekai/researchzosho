package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code allow} on the reading calls and on a research run (2026-12-15), against a stand-in on this machine's loopback that records what
 * reaches the wire: sent as the library takes it, an array of names, and left out when the caller gives none, so a call without it is the
 * same call as before.
 */
class LibrarianClientAllowTest {
    static final ObjectMapper M = new ObjectMapper();
    record Seen(String path, JsonNode body) { }
    static HttpServer server;
    static final List<Seen> seen = new CopyOnWriteArrayList<>();

    @BeforeAll static void up() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            byte[] in = x.getRequestBody().readAllBytes();
            seen.add(new Seen(x.getRequestURI().getPath(), in.length == 0 ? M.createObjectNode() : M.readTree(in)));
            String path = x.getRequestURI().getPath();
            String answer = path.endsWith("/get") ? "{\"entry\":{\"id\":\"I-0002-a-report-about-garden-tools\"}}" : path.endsWith("/research") ? "{\"job_id\":\"J-0001\",\"state\":\"queued\"}" : "{\"locator\":\"https://tools.example/handles\",\"text\":\"Garden tools.\"}";
            byte[] b = answer.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        server.start();
    }
    @AfterAll static void down() { server.stop(0); }
    @BeforeEach void clear() { seen.clear(); }

    static LibrarianClient client() { return new LibrarianClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), null); }

    @Test
    void getAndReadCarryAllowAsAnArrayAndLeaveItOutWithout() {
        LibrarianClient c = client();
        assertEquals("I-0002-a-report-about-garden-tools", c.get("I-0002-a-report-about-garden-tools", null, List.of("explicit")).path("id").asText());
        assertEquals("[\"explicit\"]", seen.get(0).body().path("allow").toString());
        assertEquals("/v1/get", seen.get(0).path());
        c.get("I-0002-a-report-about-garden-tools");
        assertFalse(seen.get(1).body().has("allow"), "without it the call is the call it was: " + seen.get(1).body());
        c.get("I-0002-a-report-about-garden-tools", "garden", null);
        assertFalse(seen.get(2).body().has("allow"));
        assertEquals("garden", seen.get(2).body().path("find").asText());
        c.read("https://tools.example/handles", 500, List.of("explicit", "howto"));
        assertEquals("[\"explicit\",\"howto\"]", seen.get(3).body().path("allow").toString());
        assertEquals("/v1/read", seen.get(3).path());
        c.read("https://tools.example/handles", 500);
        assertFalse(seen.get(4).body().has("allow"));
    }

    @Test
    void aResearchRunCarriesAllowWhenGiven() {
        LibrarianClient c = client();
        c.research("Which garden tools last longest?", "broad", 0, 0, List.of(), "both", List.of(), null, null, List.of("explicit"));
        assertEquals("[\"explicit\"]", seen.get(0).body().path("allow").toString());
        c.research("Which garden tools last longest?", "broad", 0, 0, List.of(), "both", List.of(), null, null);
        assertFalse(seen.get(1).body().has("allow"), "the run without it, as before");
    }
}
