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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A chat template that reads both enable_thinking and reasoning_effort, has the level "off", and raises when the two disagree (a model
 * released 2026-12-04, measured against llama.cpp b12977): every request of this library that switches thinking off met HTTP 500, the
 * quick checks whatever the server's flags (they ask "low" beside thinking off) and the rest on a server started with a level. The drive
 * learns it from the refusal and says "off" in every request that switches thinking off; nothing else, and no other drive, changes
 * (DriveThinkingPinTest pins today's models byte for byte).
 */
class DriveThinkingOffLevelTest {
    static final ObjectMapper M = new ObjectMapper();
    final List<HttpServer> servers = new ArrayList<>();
    final List<ExecutorService> pools = new ArrayList<>();
    /** The models of the stand-in that think through a small budget whatever they are told, and answer with room. */
    final Set<String> thinkAlways = ConcurrentHashMap.newKeySet();

    @AfterEach void back() { servers.forEach(s -> s.stop(0)); pools.forEach(ExecutorService::shutdownNow); Config.provide(Map.of()); DriveClient.streamTo(null); }

    /**
     * What the template of 2026-12-04 raises on under llama.cpp, null when it renders: the request's template settings over the ones the
     * server was started with, and enable_thinking true when neither says (llama.cpp's own default).
     */
    static String raised(JsonNode kwargs, String serverLevel) {
        ObjectNode merged = M.createObjectNode();
        if (serverLevel != null) merged.put("reasoning_effort", serverLevel);
        if (kwargs != null && kwargs.isObject()) merged.setAll((ObjectNode) kwargs.deepCopy());
        boolean on = !merged.path("enable_thinking").isBoolean() || merged.path("enable_thinking").asBoolean();
        String effort = merged.path("reasoning_effort").isTextual() ? merged.path("reasoning_effort").asText() : null;
        if (effort != null && !List.of("xhigh", "high", "low", "off").contains(effort)) return "Unexpected reasoning effort " + effort + ". Supported efforts are xhigh, high, low and off.";
        if (on && "off".equals(effort)) return "Conflicting thinking settings: enable_thinking=true with reasoning_effort=off.";
        if (!on && effort != null && !effort.equals("off")) return "Conflicting thinking settings: enable_thinking=false with reasoning_effort=" + effort + ".";
        return null;
    }

    static boolean thinks(JsonNode kwargs, String serverLevel) {
        JsonNode on = kwargs == null ? null : kwargs.path("enable_thinking");
        return on == null || !on.isBoolean() || on.asBoolean();
    }

    /** llama.cpp's 500 as it came back on 2026-12-04, its message the template's own. */
    static String error(String message) {
        ObjectNode e = M.createObjectNode();
        e.putObject("error").put("code", 500).put("message", "\n------------\nWhile executing CallExpression at line 111, column 28 in source:\n...!= 'off' -%}\n"
                + "        {{- raise_exception('Conflicting thinking settings: enable_...\n  ^\nError: Jinja Exception: " + message).put("type", "server_error");
        return e.toString();
    }

    static String said(String content) { return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\"}}],\"usage\":{\"completion_tokens\":2,\"prompt_tokens\":90}}"; }
    static String thoughtThenSaid(String content) { return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\",\"reasoning_content\":\"The user asks\"}}],\"usage\":{\"completion_tokens\":200,\"prompt_tokens\":90}}"; }
    static String thoughtOnly() { return "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"The user asks\"}}],\"usage\":{\"completion_tokens\":4,\"prompt_tokens\":90}}"; }
    static String typed() { return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"no\"},\"logprobs\":{\"content\":[{\"token\":\"no\",\"top_logprobs\":[{\"token\":\"no\",\"logprob\":-0.1},{\"token\":\"yes\",\"logprob\":-2.4}]}]}}]}"; }

    /** A chat request as the stand-in got it, and the status it answered. */
    record Asked(String model, JsonNode body, int status) {
        String level() { return body.path("chat_template_kwargs").path("reasoning_effort").asText(null); }
        boolean off() { return DriveClient.switchesThinkingOff(body); }
    }

    /** The server's /props for the new model: its levels as llama.cpp read them, "off" in neither list. */
    static final String NEW_PROPS = "{\"default_generation_settings\":{\"n_ctx\":16384},\"total_slots\":4,\"chat_template_caps\":{\"supports_reasoning_effort\":true,"
            + "\"reasoning_effort_levels\":[\"low\",\"high\",\"xhigh\"],\"reasoning_effort_rejected\":[\"minimal\",\"medium\",\"max\"]}}";

    /**
     * A stand-in llama.cpp (or llama-swap with two models behind it): each model by name runs the new template (true) or one that reads only
     * enable_thinking (false), under the level its server was started with ({@code levels}, null: none). Every chat request is recorded.
     */
    String serve(List<Asked> asked, Map<String, Boolean> newTemplate, Map<String, String> levels) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        pools.add(pool);
        s.setExecutor(pool);
        s.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            byte[] out; int code = 200; String type = "application/json";
            if ("POST".equals(x.getRequestMethod()) && path.endsWith("/chat/completions")) {
                JsonNode req = M.readTree(x.getRequestBody().readAllBytes());
                String model = req.path("model").asText();
                String level = levels.get(model);
                JsonNode kw = req.path("chat_template_kwargs");
                String raised = newTemplate.getOrDefault(model, false) ? raised(kw.isMissingNode() ? null : kw, level) : null;
                boolean stream = req.path("stream").asBoolean(false);
                if (raised != null) { code = 500; out = error(raised).getBytes(StandardCharsets.UTF_8); }
                else if (thinkAlways.contains(model) && req.path("max_tokens").asInt() < DriveClient.THINKING_ROOM) out = thoughtOnly().getBytes(StandardCharsets.UTF_8);
                else if (stream) {
                    type = "text/event-stream";
                    String word = thinks(kw.isMissingNode() ? null : kw, level) ? "an answer" : "no";
                    out = ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + word + "\"}}]}\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                } else out = (req.has("grammar") ? typed() : thinks(kw.isMissingNode() ? null : kw, level) ? thoughtThenSaid("an answer") : said("no")).getBytes(StandardCharsets.UTF_8);
                asked.add(new Asked(model, req, code));
            } else if (path.equals("/props")) out = NEW_PROPS.getBytes(StandardCharsets.UTF_8);
            else if (path.endsWith("/models")) out = "{\"data\":[{\"id\":\"m\"}]}".getBytes(StandardCharsets.UTF_8);
            else { x.getRequestBody().readAllBytes(); out = "{}".getBytes(StandardCharsets.UTF_8); code = 404; }
            x.getResponseHeaders().set("Content-Type", type);
            x.sendResponseHeaders(code, out.length);
            try (var os = x.getResponseBody()) { os.write(out); }
        });
        s.start();
        servers.add(s);
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    String serveNew(List<Asked> asked, String serverLevel) throws IOException {
        Map<String, String> levels = new HashMap<>();
        if (serverLevel != null) levels.put("m", serverLevel);
        return serve(asked, Map.of("m", true), levels);
    }

    static ArrayNode ask() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "Is the sky green? Answer yes or no."); return m; }
    static ArrayNode turn() { ArrayNode m = M.createArrayNode(); m.addObject().put("role", "user").put("content", "Hello."); return m; }
    static List<Integer> statuses(List<Asked> asked) { List<Integer> out = new ArrayList<>(); for (Asked a : asked) out.add(a.status()); return out; }
    static List<String> levels(List<Asked> asked) { List<String> out = new ArrayList<>(); for (Asked a : asked) out.add(a.level()); return out; }

    // ---- the instrument: the stand-in answers each row of the table measured against the real server ----

    @Test
    void theStandInAnswersEveryRowOfTheMeasuredTable() throws Exception {
        String[][] rows = {   // request's template settings, then the status with no level and with "low", and whether it thinks
                {"null", "200", "200", "thinks"},
                {"{\"enable_thinking\":false}", "200", "500", ""},
                {"{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}", "200", "200", ""},
                {"{\"enable_thinking\":false,\"reasoning_effort\":\"low\"}", "500", "500", ""},
                {"{\"reasoning_effort\":\"off\"}", "500", "500", ""},
                {"{\"reasoning_effort\":\"none\"}", "500", "500", ""},
        };
        for (String[] row : rows) {
            JsonNode kw = row[0].equals("null") ? null : M.readTree(row[0]);
            assertEquals(row[1], raised(kw, null) == null ? "200" : "500", row[0] + ", a server with no level");
            assertEquals(row[2], raised(kw, "low") == null ? "200" : "500", row[0] + ", a server started with low");
            if (raised(kw, null) == null) assertEquals(row[3].equals("thinks"), thinks(kw, null), row[0]);
        }
        assertEquals("Conflicting thinking settings: enable_thinking=false with reasoning_effort=low.", raised(M.readTree("{\"enable_thinking\":false}"), "low"), "the server's own level is the one named");
        assertTrue(DriveClient.refusesThinkingOffAtThatLevel(500, error(raised(M.readTree("{\"enable_thinking\":false}"), "low"))));
    }

    // ---- what the drive does with it ----

    /** A quick check on either server: refused once, asked again at once with "off", and from then on every request that switches thinking off says "off". */
    @Test
    void aQuickCheckIsRefusedOnceThenEveryRequestThatSwitchesThinkingOffSaysOff() throws Exception {
        for (String serverLevel : new String[]{null, "low"}) {
            DriveClient.forgetQuickEffort();
            List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
            DriveClient c = new DriveClient(serveNew(asked, serverLevel), "m");
            assertEquals("no", c.classify(ask(), 4), "a server started with " + serverLevel);
            assertEquals("", DriveClient.lastClassifyProblem());
            assertEquals(List.of(500, 200), statuses(asked), "one refusal, then the answer");
            assertEquals(Arrays.asList("low", "off"), levels(asked));
            assertFalse(asked.get(1).body().path("chat_template_kwargs").path("enable_thinking").asBoolean(true), "thinking still off");
            assertEquals("no", c.classify(ask(), 60));
            assertEquals("no", c.chatOps(turn(), null, 200, "none").path("content").asText(), "the conversation's turns too");
            Judge.Answer typed = new Judge(c).noul("the sky", "Is the sky green?");
            assertTrue(typed.ran() && !typed.yes(), "the typed decision too");
            assertEquals("an answer", c.chat(turn(), null, 200).path("content").asText());
            assertEquals(List.of(500, 200, 200, 200, 200, 200), statuses(asked), "no refusal after the first");
            assertEquals(Arrays.asList("low", "off", "off", "off", "off", null), levels(asked), "every request that switches thinking off says off; a turn that thinks says nothing new");
            assertFalse(asked.get(5).body().has("chat_template_kwargs"), "the thinking turn is sent as before");
        }
    }

    /** A drive whose first request only switches thinking off, on a server started with a level (this program's own install): the same. */
    @Test
    void aTurnThatOnlySwitchesThinkingOffOnAServerStartedWithALevel() throws Exception {
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        DriveClient c = new DriveClient(serveNew(asked, "low"), "m");
        assertEquals("no", c.chatOps(turn(), null, 200, "none").path("content").asText());
        assertEquals(List.of(500, 200), statuses(asked));
        assertEquals(Arrays.asList(null, "off"), levels(asked), "thinking off alone met the server's low; then off");
        assertEquals("no", c.classify(ask(), 4));
        assertEquals(List.of(500, 200, 200), statuses(asked), "the quick check after it says off from the first request");
        // the same turn on a server started with no level is taken as it is, and nothing is learnt from it
        List<Asked> plain = Collections.synchronizedList(new ArrayList<>());
        DriveClient d = new DriveClient(serveNew(plain, null), "m");
        assertEquals("no", d.chatOps(turn(), null, 200, "none").path("content").asText());
        assertEquals(List.of(200), statuses(plain));
        assertNull(plain.get(0).level(), "sent as before");
    }

    /** The typed decision first, on a drive that has not met the template yet: refused once, asked again with off, its answer read. */
    @Test
    void aTypedDecisionFirst() throws Exception {
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        DriveClient c = new DriveClient(serveNew(asked, "low"), "m");
        Judge.Answer a = new Judge(c).noul("the sky", "Is the sky green?");
        assertTrue(a.ran(), Judge.lastProblem());
        assertFalse(a.yes());
        assertEquals(List.of(500, 200), statuses(asked));
        assertEquals(Arrays.asList("low", "off"), levels(asked));
        assertTrue(asked.get(1).body().has("grammar"), "the same typed request");
    }

    /** A level the person set for the drive stands in the turns that think; beside thinking off, where such a template refuses it, "off" takes its place. */
    @Test
    void theDrivesOwnLevelStandsWhereTheTemplateTakesIt() throws Exception {
        Config.provide(Map.of("RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS", "{\"reasoning_effort\":\"high\"}"));
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        DriveClient c = new DriveClient(serveNew(asked, null), "m");
        assertEquals("no", c.classify(ask(), 4));
        assertEquals(List.of(500, 200), statuses(asked));
        assertEquals(Arrays.asList("high", "off"), levels(asked));
        assertEquals("no", c.chatOps(turn(), null, 200, "none").path("content").asText());
        assertEquals("an answer", c.chat(turn(), null, 200).path("content").asText());
        assertEquals(List.of(500, 200, 200, 200), statuses(asked));
        assertEquals(Arrays.asList("high", "off", "off", "high"), levels(asked), "the turn that thinks keeps the person's level");
    }

    /** Two drives at once on one address (two models behind one proxy), one with the new template: only that one changes, and each refusal is answered. */
    @Test
    void twoDrivesAtOnce() throws Exception {
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        Map<String, String> levels = Map.of("new", "low", "old", "low");
        String url = serve(asked, Map.of("new", true, "old", false), levels);
        DriveClient fresh = new DriveClient(url, "new"), today = new DriveClient(url, "old");
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads * 2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> answers = new ArrayList<>();
            for (int i = 0; i < threads; i++) for (DriveClient d : List.of(fresh, today)) {
                Callable<String> check = () -> { go.await(); String a = d.classify(ask(), 4); return a + "|" + DriveClient.lastClassifyProblem(); };
                answers.add(pool.submit(check));
            }
            go.countDown();
            for (Future<String> f : answers) assertEquals("no|", f.get(30, TimeUnit.SECONDS), "every check answered");
        } finally { pool.shutdownNow(); }
        List<Asked> ofNew = new ArrayList<>(), ofOld = new ArrayList<>();
        for (Asked a : asked) (a.model().equals("new") ? ofNew : ofOld).add(a);
        assertEquals(threads, ofOld.size(), "the drive of today's template: one request each");
        for (Asked a : ofOld) { assertEquals(200, a.status()); assertEquals("low", a.level(), "sent as before: " + a.body()); }
        long refused = ofNew.stream().filter(a -> a.status() == 500).count();
        assertTrue(refused >= 1 && refused <= threads, "at most one refusal for each check that raced the first: " + refused);
        assertEquals(threads + refused, ofNew.size(), "each refused check asked once more, no more");
        for (Asked a : ofNew) assertEquals(a.status() == 500 ? "low" : "off", a.level());
        asked.clear();
        assertEquals("no", fresh.classify(ask(), 4));
        assertEquals("no", today.classify(ask(), 4));
        assertEquals(List.of(200, 200), statuses(asked));
        assertEquals(List.of("off", "low"), levels(asked));
    }

    /** A restart of the program knows nothing it learnt: the first request is refused once again and learnt again. */
    @Test
    void aRestartLearnsItAgainAtTheFirstRefusal() throws Exception {
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        String url = serveNew(asked, "low");
        assertEquals("no", new DriveClient(url, "m").classify(ask(), 4));
        DriveClient.forgetQuickEffort();   // what a new process knows of its drives: nothing
        DriveClient again = new DriveClient(url, "m");
        assertEquals("no", again.classify(ask(), 4));
        assertEquals("no", again.classify(ask(), 4));
        assertEquals(List.of(500, 200, 500, 200, 200), statuses(asked));
        assertEquals(Arrays.asList("low", "off", "low", "off", "off"), levels(asked));
    }

    /** A streamed conversation: the refused stream teaches the drive, the same turn is asked once more without the stream, and the next turns stream with "off". */
    @Test
    void aStreamedTurnLearnsItToo() throws Exception {
        Config.provide(Map.of("RESEARCHZOSHO_STREAM", "on"));
        StringBuilder shown = new StringBuilder();
        DriveClient.streamTo(shown::append);
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        DriveClient c = new DriveClient(serveNew(asked, "low"), "m");
        assertEquals("no", c.chatOps(turn(), null, 200, "none").path("content").asText());
        assertEquals("no", c.chatOps(turn(), null, 200, "none").path("content").asText());
        assertEquals(List.of(500, 200, 200), statuses(asked));
        assertEquals(Arrays.asList(null, "off", "off"), levels(asked));
        assertEquals(List.of(true, false, true), asked.stream().map(a -> a.body().path("stream").asBoolean()).toList(), "the stream, the plain ask after it, then streamed again");
        assertEquals("no", shown.toString(), "the second turn was shown as it came");
    }

    /**
     * A model that thinks on a quick check although its template was told "off": "off" is the lowest level it has, and is what the drive
     * remembers for its quick checks (never the lowest the server lists, which such a template refuses beside thinking off); its checks are
     * given room as at any lowest level.
     */
    @Test
    void aModelThatThinksEvenAtOffKeepsOffAndIsGivenRoom() throws Exception {
        thinkAlways.add("m");
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        DriveClient c = new DriveClient(serveNew(asked, "low"), "m");
        assertEquals("no", c.classify(ask(), 4));
        assertEquals("off", c.learntQuickEffort(), "the template's own lowest level, not the server's \"low\"");
        assertEquals("no", c.classify(ask(), 4));
        assertEquals("no", c.classify(ask(), 4));
        assertEquals(List.of(500, 200, 200, 200, 200, 200), statuses(asked));
        assertEquals(Arrays.asList("low", "off", "off", "off", "off", "off"), levels(asked));
        List<Integer> max = new ArrayList<>(); for (Asked a : asked) max.add(a.body().path("max_tokens").asInt());
        int room = DriveClient.THINKING_ROOM;
        assertEquals(List.of(4, 4, room, 4, room, 4 + room), max, "asked again with room, then room from the first request");
    }

    // ---- what is left as it was ----

    /** Any other error is no refusal of the level: nothing learnt, nothing asked again with "off". */
    @Test
    void anotherErrorIsLeftAsItWas() throws Exception {
        List<Asked> asked = Collections.synchronizedList(new ArrayList<>());
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            byte[] out; int code;
            if (x.getRequestURI().getPath().endsWith("/chat/completions")) {
                JsonNode req = M.readTree(x.getRequestBody().readAllBytes());
                asked.add(new Asked("m", req, 500));
                out = error("Unexpected reasoning effort none. Supported efforts are xhigh, high, low and off.").getBytes(StandardCharsets.UTF_8); code = 500;
            } else { x.getRequestBody().readAllBytes(); out = "{}".getBytes(StandardCharsets.UTF_8); code = 404; }
            x.sendResponseHeaders(code, out.length);
            try (var os = x.getResponseBody()) { os.write(out); }
        });
        s.start(); servers.add(s);
        DriveClient c = new DriveClient("http://127.0.0.1:" + s.getAddress().getPort(), "m");
        assertEquals("", c.classify(ask(), 4));
        assertEquals("", c.classify(ask(), 4));
        assertEquals(Arrays.asList("low", "low"), levels(asked), "asked once each, as before");
        assertTrue(DriveClient.lastClassifyProblem().contains("HTTP 500"), DriveClient.lastClassifyProblem());
        // the refusal's own words, read by themselves
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(500, error("Conflicting thinking settings: enable_thinking=true with reasoning_effort=off.")), "thinking on with off: not ours to mend");
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(400, error("Conflicting thinking settings: enable_thinking=false with reasoning_effort=low.")));
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(500, "{\"error\":{\"message\":\"the model's output does not match the expected peg-native format\"}}"));
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(500, null));
    }

    /** A request that did not switch thinking off, a request that said "off" already, and a hosted API are never sent again with "off". */
    @Test
    void onlyARequestThatSwitchedThinkingOffOnAServerOfItsOwnIsMended() throws Exception {
        String refusal = error("Conflicting thinking settings: enable_thinking=false with reasoning_effort=low.");
        DriveClient local = new DriveClient("http://127.0.0.1:9", "m");
        ObjectNode thinking = (ObjectNode) M.readTree("{\"model\":\"m\",\"messages\":[]}");
        assertFalse(local.learnOffLevel(thinking, 500, refusal));
        assertEquals("{\"model\":\"m\",\"messages\":[]}", thinking.toString());
        ObjectNode saidOff = (ObjectNode) M.readTree("{\"chat_template_kwargs\":{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}}");
        assertFalse(local.learnOffLevel(saidOff, 500, refusal), "asked once with off: never again");
        ObjectNode quick = (ObjectNode) M.readTree("{\"chat_template_kwargs\":{\"enable_thinking\":false,\"reasoning_effort\":\"low\"}}");
        DriveClient hosted = new DriveClient("https://api.together.xyz", "m");
        assertFalse(hosted.learnOffLevel(quick, 500, refusal));
        assertEquals("low", quick.path("chat_template_kwargs").path("reasoning_effort").asText(), "a hosted API's request is left as it was");
        ObjectNode later = (ObjectNode) M.readTree("{\"chat_template_kwargs\":{\"enable_thinking\":false,\"reasoning_effort\":\"low\"}}");
        assertFalse(hosted.offLevel(later));
        assertTrue(local.learnOffLevel(quick, 500, refusal), "the same refusal from a server of its own is mended");
        assertEquals("off", quick.path("chat_template_kwargs").path("reasoning_effort").asText());
        assertFalse(new DriveClient("http://127.0.0.1:9", "another").offLevel(later), "learnt for the drive that refused, by address and model");
    }
}
