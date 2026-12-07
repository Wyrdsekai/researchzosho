package org.researchzosho.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.researchzosho.Config;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the models this library works with today are sent when their thinking is switched off, pinned byte for byte before the change of
 * 2026-12-04 that fits a chat template with a level "off" (DriveThinkingOffLevelTest): a template that reads only enable_thinking (the
 * 27B's), one that reads only reasoning_effort (Inkling 2 Mini's), gpt-oss's, and a server with no /props page. Each is asked the same
 * things: two quick checks, a typed decision, a conversation turn with thinking off, a turn with thinking on, and a quick check and a
 * conversation turn under template settings the person set for the drive. Every request body is compared whole, in the order sent.
 */
class DriveThinkingPinTest {
    static final ObjectMapper M = new ObjectMapper();
    static final int ROOM = DriveClient.THINKING_ROOM;
    HttpServer server;

    @AfterEach void back() { if (server != null) server.stop(0); Config.provide(Map.of()); }

    static String said(String content) { return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\"}}],\"usage\":{\"completion_tokens\":2,\"prompt_tokens\":90}}"; }
    static String thoughtThenSaid(String content) { return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\",\"reasoning_content\":\"The user asks\"}}],\"usage\":{\"completion_tokens\":200,\"prompt_tokens\":90}}"; }
    static String thoughtOnly() { return "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"The user asks\"}}],\"usage\":{\"completion_tokens\":4,\"prompt_tokens\":90}}"; }
    static String typed() { return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"no\"},\"logprobs\":{\"content\":[{\"token\":\"no\",\"top_logprobs\":[{\"token\":\"no\",\"logprob\":-0.1},{\"token\":\"yes\",\"logprob\":-2.4}]}]}}]}"; }

    /** A stand-in model server: every chat request's body recorded as it came, answered by {@code answer}; /props by {@code props} (null: no such page). */
    String serve(List<String> bodies, Function<JsonNode, String> answer, String props) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            byte[] out; int code = 200;
            String path = x.getRequestURI().getPath();
            if ("POST".equals(x.getRequestMethod()) && path.endsWith("/chat/completions")) {
                String raw = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                bodies.add(raw);
                JsonNode req = M.readTree(raw);
                out = (req.has("grammar") ? typed() : answer.apply(req)).getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/props") && props != null) out = props.getBytes(StandardCharsets.UTF_8);
            else if (path.endsWith("/models")) out = "{\"data\":[{\"id\":\"m\"}]}".getBytes(StandardCharsets.UTF_8);
            else { x.getRequestBody().readAllBytes(); out = "{}".getBytes(StandardCharsets.UTF_8); code = 404; }
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(code, out.length);
            try (var os = x.getResponseBody()) { os.write(out); }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static ArrayNode ask() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "Is the sky green? Answer yes or no."); return m; }
    static ArrayNode turn() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "Hello."); return m; }

    /** The same things asked of every drive, the bodies sent returned in order. */
    List<String> askEverything(Function<JsonNode, String> answer, String props) throws Exception {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        String url = serve(bodies, answer, props);
        DriveClient c = new DriveClient(url, "m");
        c.classify(ask(), 4);
        c.classify(ask(), 60);
        new Judge(c).noul("the sky", "Is the sky green?");
        c.chatOps(turn(), null, 200, "none");
        c.chat(turn(), null, 200);
        Config.provide(Map.of("RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS", "{\"reasoning_effort\":\"high\"}"));
        c.classify(ask(), 4);
        c.chatOps(turn(), null, 200, "none");
        Config.provide(Map.of());
        return new ArrayList<>(bodies);
    }

    static final String Q = "\"messages\":[{\"role\":\"user\",\"content\":\"Is the sky green? Answer yes or no.\"}]";
    static final String TYPED = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"STATE:\\nthe sky\\n\\nQUESTION: Is the sky green? Answer yes or no.\"}],\"max_tokens\":1,\"stream\":false,"
            + "\"temperature\":0.0,\"chat_template_kwargs\":{\"enable_thinking\":false,\"reasoning_effort\":\"%s\"},\"grammar\":\"root ::= \\\"yes\\\" | \\\"Yes\\\" | \\\"no\\\" | \\\"No\\\"\",\"logprobs\":true,\"top_logprobs\":20}";
    static final String OFF_TURN = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"Hello.\"}],\"max_tokens\":200,\"temperature\":0.0,\"chat_template_kwargs\":{\"enable_thinking\":false},\"stream\":false}";
    static final String ON_TURN = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"Hello.\"}],\"max_tokens\":200,\"temperature\":0.7,\"stream\":false}";
    static final String OWN_OFF_TURN = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"Hello.\"}],\"max_tokens\":200,\"temperature\":0.0,\"chat_template_kwargs\":{\"reasoning_effort\":\"high\",\"enable_thinking\":false},\"stream\":false}";
    static String quick(int max, String level) { return "{\"model\":\"m\"," + Q + ",\"max_tokens\":" + max + ",\"temperature\":0.0,\"chat_template_kwargs\":{\"enable_thinking\":false,\"reasoning_effort\":\"" + level + "\"},\"stream\":false}"; }
    static String ownQuick(int max, String level) { return "{\"model\":\"m\"," + Q + ",\"max_tokens\":" + max + ",\"temperature\":0.0,\"chat_template_kwargs\":{\"reasoning_effort\":\"" + level + "\",\"enable_thinking\":false},\"stream\":false}"; }

    /** The 27B's template reads enable_thinking only: off, it answers at once. */
    @Test
    void aTemplateThatReadsOnlyEnableThinking() throws Exception {
        String props = "{\"default_generation_settings\":{\"n_ctx\":32768},\"total_slots\":4,\"chat_template_caps\":{\"supports_reasoning_effort\":false}}";
        List<String> sent = askEverything(r -> r.path("chat_template_kwargs").path("enable_thinking").asBoolean(true) ? thoughtThenSaid("an answer") : said("no"), props);
        assertEquals(String.join("\n", List.of(
                quick(4, "low"), quick(60, "low"), TYPED.formatted("low"), OFF_TURN, ON_TURN,
                ownQuick(4, "high"), OWN_OFF_TURN)), String.join("\n", sent));
    }

    /** Inkling 2 Mini's template reads reasoning_effort only and thinks unless told "none", the lowest level its server lists. */
    @Test
    void aTemplateThatReadsOnlyReasoningEffort() throws Exception {
        String props = "{\"default_generation_settings\":{\"n_ctx\":32768},\"chat_template_caps\":{\"supports_reasoning_effort\":true,"
                + "\"reasoning_effort_levels\":[\"none\",\"minimal\",\"low\",\"medium\",\"high\",\"max\"],\"reasoning_effort_rejected\":[]}}";
        List<String> sent = askEverything(r -> "none".equals(r.path("chat_template_kwargs").path("reasoning_effort").asText("")) ? said("no")
                : r.path("max_tokens").asInt() >= ROOM ? thoughtThenSaid("no") : thoughtOnly(), props);
        assertEquals(String.join("\n", List.of(
                quick(4, "low"), quick(ROOM, "none"), quick(60, "none"), TYPED.formatted("none"), OFF_TURN, ON_TURN,
                ownQuick(4, "high"), ownQuick(ROOM, "high"), OWN_OFF_TURN)), String.join("\n", sent));
    }

    /** gpt-oss reasons whatever it is told: each quick check is asked at "low", the lowest level its server lists, and again with room. */
    @Test
    void gptOssTemplate() throws Exception {
        String props = "{\"default_generation_settings\":{\"n_ctx\":32768},\"chat_template_caps\":{\"supports_reasoning_effort\":true,"
                + "\"reasoning_effort_levels\":[\"low\",\"medium\",\"high\"],\"reasoning_effort_rejected\":[]}}";
        List<String> sent = askEverything(r -> r.path("max_tokens").asInt() >= ROOM ? thoughtThenSaid("no") : thoughtOnly(), props);
        assertEquals(String.join("\n", List.of(
                quick(4, "low"), quick(ROOM, "low"), quick(60, "low"), quick(ROOM, "low"), TYPED.formatted("low"), OFF_TURN, ON_TURN,
                ownQuick(4 + ROOM, "high"), OWN_OFF_TURN)), String.join("\n", sent));
    }

    /** A server with no /props page (another kind of server): asked as every quick check asks. */
    @Test
    void aServerWithNoPropsPage() throws Exception {
        List<String> sent = askEverything(r -> said("no"), null);
        assertEquals(String.join("\n", List.of(
                quick(4, "low"), quick(60, "low"), TYPED.formatted("low"), OFF_TURN, ON_TURN,
                ownQuick(4, "high"), OWN_OFF_TURN)), String.join("\n", sent));
    }
}
