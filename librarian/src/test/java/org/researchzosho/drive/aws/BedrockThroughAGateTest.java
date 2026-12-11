package org.researchzosho.drive.aws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.researchzosho.drive.Gated;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A library under an account service and Amazon Bedrock (0.8.8): it is given the gate's address for the runtime of a region, sends its
 * calls there unsigned and reads no AWS identity, acts on what a request got wrong as before, and tells the person the service's words,
 * never AWS's.
 */
class BedrockThroughAGateTest {

    static final ObjectMapper J = new ObjectMapper();
    static final String GATE = "http://127.0.0.1:4711/lib/lib_a/gate/https/bedrock-runtime.eu-west-1.amazonaws.com";
    static final String REPLY = "{\"output\":{\"message\":{\"content\":[{\"text\":\"hello\"}]}},\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":3,\"outputTokens\":1}}";
    /** What AWS's refusals hold that no person under a service is shown: an AWS resource and an account's number. */
    static final String AWS_TEXT = "User: arn:aws:sts::123456789012:assumed-role/service-role/i-0abc is not authorized to perform: bedrock:InvokeModel on resource: arn:aws:bedrock:eu-west-1::foundation-model/x (account 123456789012)";

    static ObjectNode ask() throws Exception { return (ObjectNode) J.readTree("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":50,\"tool_choice\":\"required\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"finish\"}}]}"); }

    /** A Bedrock behind a gate whose transport is {@code t}, which must never read an AWS identity. */
    static Bedrock gated(Bedrock.Transport t) {
        return new Bedrock(Bedrock.settings(GATE, k -> null, Map.of()), t, p -> { throw new AssertionError("a library under a service read an AWS identity"); }, ms -> { });
    }

    @Test
    void theGatesAddressNamesTheRegionAndIsBedrockAndAServicesSettingBecomesAwssAddress() {
        Bedrock.Settings s = Bedrock.settings(GATE, k -> null, Map.of());
        assertEquals("eu-west-1", s.region());
        assertTrue(s.gated());
        assertEquals(GATE, s.gate());
        assertTrue(Bedrock.is(GATE), "a gate's address that stands for Bedrock is Bedrock");
        assertFalse(Bedrock.is("http://127.0.0.1:4711/lib/lib_a/gate/https/api.example/v1"));
        assertFalse(Bedrock.settings("bedrock:us-east-1", k -> null, Map.of()).gated());
        assertEquals("https://bedrock-runtime.eu-west-1.amazonaws.com", Bedrock.address("bedrock:eu-west-1", k -> null, Map.of()));
        assertEquals("https://bedrock-runtime.ap-northeast-1.amazonaws.com", Bedrock.address("bedrock", k -> k.endsWith("REGION") ? "ap-northeast-1" : null, Map.of()));
        assertEquals("https://bedrock-runtime.cn-north-1.amazonaws.com.cn", Bedrock.address("bedrock:cn-north-1", k -> null, Map.of()), "the region decides the domain: no partition setting is needed");
        assertEquals("https://bedrock-runtime.us-west-2.amazonaws.com", Bedrock.address("https://bedrock-runtime.us-west-2.amazonaws.com/", k -> null, Map.of()));
        assertNull(Bedrock.address("bedrock", k -> null, Map.of()), "no region: no address");
        assertNull(Bedrock.address(GATE, k -> null, Map.of()), "a gate's address is a gate's already");
        assertNull(Bedrock.address("https://api.example/v1", k -> null, Map.of()));
    }

    @Test
    void aCallGoesToTheGateUnsignedAndAnEmbeddingToo() throws Exception {
        List<String> seen = new ArrayList<>();
        Bedrock b = gated((method, uri, headers, body, timeout) -> {
            seen.add(method + " " + uri + " " + headers.keySet());
            return uri.getPath().endsWith("/invoke") ? new Bedrock.Answer(200, "{\"embedding\":[0.1,0.2],\"inputTextTokenCount\":3}") : new Bedrock.Answer(200, REPLY);
        });
        assertEquals("hello", b.chat("anthropic.claude-sonnet-4-20250514-v1:0", ask(), Duration.ofSeconds(5)).path("choices").get(0).path("message").path("content").asText());
        assertEquals(2, b.embed("amazon.titan-embed-text-v2:0", "a text", 0).length);
        assertEquals(List.of("POST " + GATE + "/model/anthropic.claude-sonnet-4-20250514-v1%3A0/converse [content-type]",
                "POST " + GATE + "/model/amazon.titan-embed-text-v2%3A0/invoke [content-type]"), seen, "to the gate, with no signature and no token");
        assertTrue(Gated.billable(GATE + "/model/x/converse") && Gated.billable(GATE + "/model/x/invoke"), "both are calls that cost, marked with their use for the gate");
        assertFalse(Gated.billable(GATE + "/model/x/converse-stream"), "the program does not stream from Bedrock");
    }

    @Test
    void whatARequestGotWrongIsStillActedOnThroughTheGate() throws Exception {
        AtomicInteger n = new AtomicInteger();
        List<String> sent = new ArrayList<>();
        Bedrock b = gated((method, uri, headers, body, timeout) -> {
            sent.add(new String(body));
            return switch (n.incrementAndGet()) {
                case 1 -> new Bedrock.Answer(400, "{\"message\":\"This model doesn't support the toolConfig.toolChoice.any field. Remove toolConfig.toolChoice.any and try again.\"}");
                case 2 -> new Bedrock.Answer(429, "{\"message\":\"The service's model is busy.\"}");
                default -> new Bedrock.Answer(200, REPLY);
            };
        });
        assertEquals("hello", b.chat("m", ask(), Duration.ofSeconds(5)).path("choices").get(0).path("message").path("content").asText());
        assertTrue(sent.get(0).contains("toolChoice") && !sent.get(1).contains("toolChoice"), "the tool choice dropped, as without a gate");
        assertEquals(3, n.get(), "and busy waited out");
    }

    /**
     * What the program writes passes the gate's check, and nothing else does (0.8.8): every request {@link Bedrock#chat} and
     * {@link Bedrock#embed} sent here, from chat-completions requests with every part the program uses, is made only of what the check allows.
     */
    @Test
    void everyRequestTheProgramWritesIsOneTheGatePasses() throws Exception {
        List<String> sent = new ArrayList<>();
        Bedrock b = gated((method, uri, headers, body, timeout) -> {
            sent.add(new String(body));
            return uri.getPath().endsWith("/invoke") ? new Bedrock.Answer(200, "{\"embedding\":[0.1,0.2],\"embeddings\":[[0.1,0.2]]}") : new Bedrock.Answer(200, REPLY);
        });
        String[] chats = {
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "{\"messages\":[{\"role\":\"system\",\"content\":\"be brief\"},{\"role\":\"developer\",\"content\":[{\"type\":\"text\",\"text\":\"and plain\"}]},"
                        + "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"look\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpg;base64,aGk=\"}}]},"
                        + "{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}},"
                        + "{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"not json\"}}]},"
                        + "{\"role\":\"tool\",\"tool_call_id\":\"c1\",\"content\":\"found\"},{\"role\":\"tool\",\"tool_call_id\":\"c2\",\"content\":\"\"}],"
                        + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"search\",\"description\":\"\",\"parameters\":{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}}}}},"
                        + "{\"type\":\"function\",\"function\":{\"name\":\"done\"}}],\"tool_choice\":\"required\",\"max_tokens\":50,\"temperature\":0.2,\"top_p\":0.9,\"stop\":[\"END\"]}",
                "{\"messages\":[{\"role\":\"assistant\",\"content\":\"first\"},{\"role\":\"user\",\"content\":\"then\"}],\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"done\"}}],"
                        + "\"tool_choice\":{\"type\":\"function\",\"function\":{\"name\":\"done\"}},\"max_completion_tokens\":9,\"stop\":\"END\"}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"done\"}}],\"tool_choice\":\"auto\"}"};
        for (String chat : chats) b.chat("m", J.readTree(chat), Duration.ofSeconds(5));
        b.embed("amazon.titan-embed-text-v2:0", "a text", 256);
        b.embed("amazon.titan-embed-text-v1", "a text", 0);
        b.embed("cohere.embed-english-v3", "a text", 0);
        assertEquals(chats.length + 3, sent.size());
        for (int i = 0; i < sent.size(); i++) {
            String odd = i < chats.length ? Converse.notOurs(J.readTree(sent.get(i))) : Bedrock.notOursToEmbed(J.readTree(sent.get(i)));
            assertNull(odd, "a request the program wrote: " + sent.get(i));
        }
        assertNull(Converse.notOurs(Converse.withoutToolChoice((ObjectNode) J.readTree(sent.get(1)))), "and the same without its tool choice, as it asks again");
        assertNotNull(Converse.notOurs(J.readTree("{\"messages\":[],\"serviceTier\":{\"type\":\"flex\"}}")), "the instrument refuses what the program does not write");
    }

    @Test
    void everyRefusalIsSaidInTheServicesWordsWithNothingOfAws() {
        for (int status : new int[]{400, 401, 403, 404, 408, 424, 429, 500, 502, 503}) {
            Bedrock b = gated((method, uri, headers, body, timeout) -> new Bedrock.Answer(status, "{\"message\":" + J.writeValueAsString(AWS_TEXT) + "}"));
            RuntimeException e = assertThrows(RuntimeException.class, () -> b.chat("m", J.createObjectNode().put("max_tokens", 5).set("messages", J.readTree("[{\"role\":\"user\",\"content\":\"hi\"}]")), Duration.ofSeconds(5)), String.valueOf(status));
            assertFalse(e.getMessage().contains("arn:") || e.getMessage().contains("123456789012") || e.getMessage().contains("AWS said"), status + ": " + e.getMessage());
            assertTrue(e.getMessage().startsWith("The service's model"), status + ": " + e.getMessage());
        }
        // the gate's own no, marked as the gate's: the person is told the gate's sentence, as for a cap
        String no = "{\"rz_gate\":true,\"error\":{\"code\":\"unavailable\",\"message\":\"The service's model could not be used just now. Whoever runs the service can see why in the service's log.\"}}";
        Gated.Refused r = assertThrows(Gated.Refused.class, () -> gated((method, uri, headers, body, timeout) -> new Bedrock.Answer(403, no)).chat("m", ask(), Duration.ofSeconds(5)));
        assertEquals("The service's model could not be used just now. Whoever runs the service can see why in the service's log.", r.getMessage());
    }
}
