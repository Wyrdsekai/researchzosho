package org.researchzosho.drive;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A model server of the test's own on 127.0.0.1 that can go away and come back: it answers every completion with {@code reply}; says it is
 * loading its model (503); refuses the key (401); or takes each request and drops it unanswered, as a server that restarted or a machine that froze does. Each
 * request it does not answer releases a permit of {@link #missed}, so a test waits for the outage to be seen by counting, never by time.
 */
public final class ModelStandIn implements AutoCloseable {

    public enum Mode { UP, LOADING, GONE, REFUSES_KEY }

    private final HttpServer server;
    private volatile Mode mode = Mode.UP;
    private volatile String reply = "an answer";
    /** One permit for every request the stand-in did not answer. */
    public final Semaphore missed = new Semaphore(0);
    /** Completions answered. */
    public final AtomicInteger answered = new AtomicInteger();

    public ModelStandIn() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    public void mode(Mode m) { mode = m; }
    public Mode mode() { return mode; }
    public void reply(String r) { reply = r; }

    /** Waits until {@code n} requests went unanswered; false when they did not within ten seconds. */
    public boolean missedAtLeast(int n) throws InterruptedException { return missed.tryAcquire(n, 10, TimeUnit.SECONDS); }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            ex.getRequestBody().readAllBytes();
            Mode m = mode;
            if (m == Mode.GONE) { missed.release(); return; }   // taken and dropped: closed with no answer at all
            String path = ex.getRequestURI().getPath();
            if (m == Mode.REFUSES_KEY) { missed.release(); send(ex, 401, "{\"error\":{\"message\":\"Invalid API key\",\"type\":\"invalid_request_error\"}}"); return; }
            if (m == Mode.LOADING) { missed.release(); send(ex, 503, "{\"error\":{\"code\":503,\"message\":\"Loading model\",\"type\":\"unavailable_error\"}}"); return; }
            if (path.endsWith("/chat/completions")) {
                answered.incrementAndGet();
                send(ex, 200, "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + reply + "\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}");
            } else if (path.equals("/props")) send(ex, 200, "{\"default_generation_settings\":{\"n_ctx\":16384,\"params\":{}},\"total_slots\":1}");
            else if (path.endsWith("/models")) send(ex, 200, "{\"data\":[{\"id\":\"stand-in\"}]}");
            else send(ex, 404, "{}");
        }
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
    }

    @Override public void close() { server.stop(0); }
}
