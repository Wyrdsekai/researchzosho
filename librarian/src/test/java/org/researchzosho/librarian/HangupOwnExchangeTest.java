package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The blanks of a quick answer belong to the one request they were started for. The JDK's server keeps a request's attributes in a map
 * that every request of its context shares; the daemon gives each request a map of its own, and the call's own is taken for an answer
 * only by the very exchange it was made for. Shown here with two requests that share one map, as the JDK's own would: the answer of the
 * second is never written into the connection of the first.
 */
class HangupOwnExchangeTest {

    /** A request as the JDK's server hands one over, its attributes in a map it shares with every other. */
    static final class Shared extends HttpExchange {
        final Map<String, Object> attributes;
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final Headers in = new Headers(), out = new Headers();
        int status = -1;
        Shared(Map<String, Object> attributes) { this.attributes = attributes; }
        @Override public Headers getRequestHeaders() { return in; }
        @Override public Headers getResponseHeaders() { return out; }
        @Override public URI getRequestURI() { return URI.create("/v1/quick"); }
        @Override public String getRequestMethod() { return "POST"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream getResponseBody() { return sent; }
        @Override public void sendResponseHeaders(int code, long length) { status = code; }
        @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 40000); }
        @Override public int getResponseCode() { return status; }
        @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 4649); }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return attributes.get(name); }
        @Override public void setAttribute(String name, Object value) { attributes.put(name, value); }
        @Override public void setStreams(InputStream i, OutputStream o) { }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }

    @Test
    void anAnswerIsNeverWrittenIntoAnotherRequestsConnection() throws Exception {
        Hangup.Ticks was = Hangup.TICKS;
        AtomicReference<BooleanSupplier> tick = new AtomicReference<>();
        Hangup.TICKS = (ms, t) -> { tick.set(t); return () -> { }; };
        try {
            Map<String, Object> shared = new HashMap<>();
            Shared first = new Shared(shared), second = new Shared(shared);
            ObjectNode answer = new ObjectMapper().createObjectNode().put("answer", "for the second caller alone");
            byte[] bytes = answer.toString().getBytes(StandardCharsets.UTF_8);
            // the first request's quick answer works long enough for one blank, and ends
            Hangup.watch(first, "A quick answer", () -> { Hangup.begun(); assertTrue(tick.get().getAsBoolean(), "a blank went out"); return null; });
            assertEquals(" ", first.sent.toString(StandardCharsets.UTF_8));
            // another request, answered while the first one's own is still in the map they share: it is answered the ordinary way
            assertFalse(Hangup.answered(second, 200, answer, bytes), "the second request has no blanks of its own: its answer is sent as every answer is");
            assertEquals(" ", first.sent.toString(StandardCharsets.UTF_8), "and nothing of it reached the first caller's connection");
            // the first request's own answer still follows its blank
            assertTrue(Hangup.answered(first, 200, answer, bytes));
            assertEquals(" " + answer, first.sent.toString(StandardCharsets.UTF_8));
        } finally { Hangup.TICKS = was; }
    }
}
