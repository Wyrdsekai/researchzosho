package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.researchzosho.drive.DriveClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A call's own model calls tell how fast the model reads a prompt (2026-12-03): each call on a thread of the call's work that wrote little
 * and read enough is timed from its send to its answer, its prompt's tokens the server did not have in its cache counted; the quick answer
 * plans its writer's prompt by that pace. A model server of the test's own on 127.0.0.1 answers with the usage it is told to; no real time
 * is asserted, only whether a pace was taken.
 */
class CallReadsTest {
    static final ObjectMapper M = new ObjectMapper();
    HttpServer server;
    volatile String usage = "{\"prompt_tokens\":3000,\"completion_tokens\":1,\"prompt_tokens_details\":{\"cached_tokens\":0}}";

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            x.getRequestBody().readAllBytes();
            String path = x.getRequestURI().getPath(), out;
            if (path.endsWith("/chat/completions")) out = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"no\"}}],\"usage\":" + usage + "}";
            else if (path.equals("/props")) out = "{\"default_generation_settings\":{\"n_ctx\":16384,\"params\":{}},\"total_slots\":4}";
            else if (path.endsWith("/models")) out = "{\"data\":[{\"id\":\"stand-in\"}]}";
            else out = "{}";
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
        }
    }

    static ArrayNode question() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "Is this page about gears? Answer yes or no."); return m; }

    String asked(CallWork work) throws Exception {
        DriveClient c = new DriveClient(url(), "stand-in");
        CompletableFuture<String> f = work.async(() -> c.classify(question(), 4));
        return f.get(20, TimeUnit.SECONDS);
    }

    @Test
    void theCallsOfACallsWorkTellHowFastTheModelReadsAndOthersDoNot() throws Exception {
        CallWork work = new CallWork("reads-test", null, new Semaphore(2), System::currentTimeMillis, 100);
        try {
            assertEquals(0, work.reads.perSecond(), "nothing timed yet");
            asked(work);
            assertEquals(0, work.reads.perSecond(), "one call is too little to say");
            asked(work);
            assertTrue(work.reads.perSecond() > 0, "two calls that read 3,000 tokens each, timed on the work's threads");
            // a call that wrote much is its writing's time too, and a prompt the server had in its cache was not read: neither is timed
            CallWork other = new CallWork("reads-test-2", null, new Semaphore(2), System::currentTimeMillis, 100);
            try {
                usage = "{\"prompt_tokens\":3000,\"completion_tokens\":40,\"prompt_tokens_details\":{\"cached_tokens\":0}}";
                asked(other); asked(other);
                usage = "{\"prompt_tokens\":3000,\"completion_tokens\":1,\"prompt_tokens_details\":{\"cached_tokens\":2900}}";
                asked(other); asked(other);
                assertEquals(0, other.reads.perSecond(), "a call that wrote forty tokens, or read a hundred, says nothing of the reading");
                assertTrue(other.reads.writesPerSecond(work.reads.perSecond()) > 0, "the calls that wrote forty tokens tell the writing pace");
            } finally { other.end(); }
            // a call on a thread of no call's work counts into none
            double pace = work.reads.perSecond();
            usage = "{\"prompt_tokens\":9000,\"completion_tokens\":1,\"prompt_tokens_details\":{\"cached_tokens\":0}}";
            new DriveClient(url(), "stand-in").classify(question(), 4);
            assertEquals(pace, work.reads.perSecond());
        } finally { work.end(); }
    }
}
