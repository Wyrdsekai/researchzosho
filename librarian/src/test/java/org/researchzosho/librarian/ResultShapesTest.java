package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.Gated;
import org.researchzosho.tools.PageCheck;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The published shape of the two results an agent waits on (library_quick, library_verify): the schemas the program gives
 * ({@link ResultShapes#of}) and the copies for people are the same bytes; the protocol's rows name the file and the same fields, required
 * and optional alike; and every result the two calls give in their scenes keeps to its schema, every field it carries described there. A
 * field the code renames or drops fails here, and so does one it adds that the schema does not describe. The scenes run on the quick
 * answer's stand-ins (QuickAnswerTest), with timers of the test's own: nothing sleeps and no real time is measured; the account service of
 * one scene is a stand-in on this machine's loopback, as in VerifyTest.
 */
class ResultShapesTest {

    private static final ObjectMapper M = new ObjectMapper();
    static final String QUICK = "library_quick", VERIFY = "library_verify";

    // ---- the check of a result against its schema, to the depth the schema states ----

    /**
     * What in {@code value} does not keep to {@code schema}, each said with where it is ({@code at}): a required field missing, a value of
     * another type, a word the schema does not list. With {@code described}, also a field of an object the schema describes the fields of
     * that it does not describe (the schema itself allows it: this is the library's own results kept to what it publishes). Empty when it
     * keeps to it. The keywords read are the ones the two schemas use: type, required, properties, items, enum.
     */
    static List<String> problems(JsonNode schema, JsonNode value, String at, boolean described) {
        List<String> out = new ArrayList<>();
        String type = schema.path("type").asText("");
        if (!type.isEmpty() && !is(value, type)) { out.add(at + " is " + value.getNodeType().name().toLowerCase(Locale.ROOT) + " " + value + ", where the schema has " + type); return out; }
        if (schema.has("enum")) {
            boolean listed = false;
            for (JsonNode e : schema.get("enum")) if (e.equals(value)) listed = true;
            if (!listed) out.add(at + " is " + value + ", none of " + schema.get("enum"));
        }
        if (value.isObject()) {
            for (JsonNode r : schema.path("required")) if (!value.has(r.asText())) out.add(at + "." + r.asText() + " is missing, which the schema marks required");
            JsonNode props = schema.path("properties");
            for (Iterator<String> it = value.fieldNames(); it.hasNext(); ) {
                String f = it.next();
                if (props.has(f)) out.addAll(problems(props.get(f), value.get(f), at + "." + f, described));
                else if (described && props.isObject()) out.add(at + "." + f + " is a field the schema does not describe");
            }
        }
        if (value.isArray() && schema.has("items")) for (int i = 0; i < value.size(); i++) out.addAll(problems(schema.get("items"), value.get(i), at + "[" + i + "]", described));
        return out;
    }

    static boolean is(JsonNode v, String type) {
        return switch (type) {
            case "object" -> v.isObject();
            case "array" -> v.isArray();
            case "string" -> v.isTextual();
            case "integer" -> v.isIntegralNumber();
            case "number" -> v.isNumber();
            case "boolean" -> v.isBoolean();
            case "null" -> v.isNull();
            default -> throw new AssertionError("a type the check does not read: " + type);
        };
    }

    /** The result {@code r} of {@code tool} keeps to its published schema, and carries no field the schema does not describe. */
    static void conforms(String tool, JsonNode r) {
        List<String> p = problems(ResultShapes.of(tool), r, tool, true);
        assertEquals(List.of(), p, "the result of " + tool + " keeps to its published shape: " + r);
    }

    // ---- the scenes ----

    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;

    @BeforeEach void home() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
    }

    @AfterEach void restore() { System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate(); Vouching.FREE.remove(); Vouching.CURRENT.remove(); }

    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    final AtomicLong clock = new AtomicLong(1_000);
    final Function<String, ContentOffer.Harm> noHarm = q -> ContentOffer.Harm.NONE;
    Function<String, ContentOffer.Harm> harm = noHarm;

    QuickAnswer.Parts quickParts() {
        return new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2), harm);
    }

    Verify.Parts verifyParts() { return new Verify.Parts(model, QuickAnswerTest.pages(), page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2)); }

    static final Patrons.Patron TESTER = new Patrons.Patron("did:key:zTester", "A tester", "test");

    JsonNode quick(String... more) throws Exception {
        ObjectNode a = M.createObjectNode().put("question", "When was the Brooklyn Bridge opened?");
        for (int i = 0; i + 1 < more.length; i += 2) a.put(more[i], more[i + 1]);
        return new LibraryProtocol(store).quick(a, TESTER, (e, q, l) -> quickParts());
    }

    JsonNode verify(String text, String... more) throws Exception {
        ObjectNode a = M.createObjectNode().put("text", text);
        for (int i = 0; i + 1 < more.length; i += 2) a.put(more[i], more[i + 1]);
        return new LibraryProtocol(store).verify(a, TESTER, (e, l) -> verifyParts());
    }

    static final String DRAFT = "The Brooklyn Bridge opened on May 24, 1883 [1]. It was the first bridge ever built across any river in America [1]. "
            + "It is loved by every visitor. It was painted green in 1900 [2].\n\n[1] " + QuickAnswerTest.BRIDGE + "\n[2] https://gone.example/page";

    /** A model whose cap is reached: anything asked on it is refused before it starts. */
    void capped() throws Exception {
        ModelEntries.Entry paid = ModelEntries.put("paid", "http://127.0.0.1:1", "stand-in-paid", "3/15", null, "0.05", null);
        Spend.record(store, "J-0001", "", paid, new long[]{1000, 0, 100}, 1.00, 1, "filed", "research");
    }

    /** The time runs out while the judge reads: the test's own timer, then a judge that does not answer until the call has ended it. */
    void theTimeRunsOut() {
        CountDownLatch never = new CountDownLatch(1);
        model.beforeJudge = () -> {
            timers.of("ceiling").complete(null);
            try { never.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("ended"); }
        };
    }

    /** {@code work} under a stand-in account service that opens the call's use and, at its end, says nothing of what it counted. */
    JsonNode underAServiceThatSaysNoFigure(Scene work) throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        HttpServer service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext(Uses.START, x -> QuickAnswerTest.answer(x, "{\"state\":\"open\",\"use\":\"u_shape\",\"ceiling_dollars\":-1,\"ceiling_minutes\":-1}"));
        service.createContext(Uses.END, x -> { QuickAnswerTest.answer(x, "{\"closed\":true}"); ended.countDown(); });
        service.start();
        String was = ServiceAccess.service;
        Hosted.begin(store);
        ServiceAccess.service = "http://127.0.0.1:" + service.getAddress().getPort();
        Vouching.CURRENT.set("a statement of the test's own");
        try {
            JsonNode r = work.run();
            assertTrue(ended.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the instrument: the use was ended at the service");
            return r;
        } finally {
            Vouching.CURRENT.remove();
            ServiceAccess.service = was;
            Hosted.end(store);
            service.stop(0);
        }
    }

    interface Scene { JsonNode run() throws Exception; }

    /** The scenes of library_quick, each by its name, with what makes it that scene checked on the result before its shape is. */
    Map<String, JsonNode> quickScenes() throws Exception {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt was the first bridge ever built across any river in America [2].\nThe bridge is loved by every New Yorker.\nOpen: the cost is disputed [3].";
        model.verdict = (s, src) -> s.contains("first bridge") ? "unsupported" : "supported";
        JsonNode answered = quick();
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", answered.path("answer").asText(), answered.toString());
        assertEquals(Set.of("supported", "unsupported", "uncited"), checks(answered));
        assertTrue(answered.path("claims").get(0).has("quote") && answered.path("open").size() == 1, answered.toString());
        out.put("answered", answered);

        search.hits = List.of();
        JsonNode nothing = quick();
        assertEquals(QuickAnswer.SAID_NO_RESULTS, nothing.path("said").asText(), nothing.toString());
        out.put("nothing found", nothing);
        search.hits = new QuickAnswerTest.Searches().hits;

        String said = "This work was stopped: the cap of the model is reached.";
        model.beforeWrite = () -> { throw new Gated.Refused(said, null, Gated.Refused.CAP); };
        JsonNode stopped = quick();
        assertEquals(said, stopped.path("said").asText(), stopped.toString());
        out.put("refused by a cap as it went", stopped);
        model.beforeWrite = () -> { };

        model.answer = "The bridge is admired by visitors from many countries [1].\nThe river below it is a tidal estuary [2].";
        theTimeRunsOut();
        JsonNode late = quick();
        assertEquals(2, late.path("checked").path("not_checked").asInt(), late.toString());
        out.put("the time up", late);
        model.beforeJudge = () -> { };
        timers.named.clear();

        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        Vouching.FREE.set(new Vouching.Free(List.of(QUICK, VERIFY), "https://accounts.example/login"));
        try {
            JsonNode free = quick();
            assertTrue(free.path("deeper").path("needs_account").asBoolean() && free.path("deeper").path("sign_in").asText().equals("https://accounts.example/login"), free.toString());
            out.put("a free caller's answer", free);
            model.beforeWrite = () -> { throw new Gated.Refused(said, null, Gated.Refused.CAP); };
            JsonNode freeStopped = quick();
            assertEquals("https://accounts.example/login", freeStopped.path("sign_in").asText(), freeStopped.toString());
            out.put("a free caller's call a limit stopped", freeStopped);
            model.beforeWrite = () -> { };
        } finally { Vouching.FREE.remove(); }

        harm = q -> ContentOffer.Harm.UNSURE;
        JsonNode helped = quick();
        assertTrue(helped.path("help").path("helplines").size() > 0, helped.toString());
        out.put("the help beside the answer", helped);
        harm = noHarm;

        JsonNode noFigure = underAServiceThatSaysNoFigure(this::quick);
        assertFalse(noFigure.path("spent").has("usd"), noFigure.toString());
        out.put("under a service that said no figure", noFigure);

        capped();   // last: a second model named can make best judgement the default for the calls that name none
        JsonNode cap = quick("model", "paid");
        assertTrue(cap.path("said").asText().startsWith("The model paid has spent $1.00 this month against its cap of $0.05. Nothing was started."), cap.toString());
        out.put("refused by a cap before it started", cap);
        return out;
    }

    /** The scenes of library_verify, likewise. */
    Map<String, JsonNode> verifyScenes() throws Exception {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        model.verdict = (s, src) -> s.contains("first bridge") ? "unsupported" : "supported";
        model.passage = (s, src) -> s.contains("opened") ? QuickAnswerTest.OPENED : "none";
        JsonNode answered = verify(DRAFT);
        assertEquals(Set.of("supported", "unsupported", "uncited", "not_checked"), checks(answered), answered.toString());
        out.put("answered", answered);

        JsonNode nothing = verify("It is the most beautiful bridge in the world. The Brooklyn Bridge opened on May 24, 1883 [7].");
        assertEquals(Set.of("uncited"), checks(nothing), nothing.toString());
        assertEquals(0, nothing.path("spent").path("pages").asInt());
        out.put("a draft with nothing to check", nothing);

        theTimeRunsOut();
        JsonNode late = verify("The bridge is admired by visitors from many countries [1]. The river below it is a tidal estuary [2].\n\n[1] " + QuickAnswerTest.BRIDGE + "\n[2] " + QuickAnswerTest.RIVER);
        assertEquals(2, late.path("checked").path("not_checked").asInt(), late.toString());
        out.put("the time up", late);
        model.beforeJudge = () -> { };
        timers.named.clear();

        Vouching.FREE.set(new Vouching.Free(List.of(QUICK, VERIFY), "https://accounts.example/login"));
        try {
            out.put("a free caller's check", verify(DRAFT));
            model.beforeJudge = () -> { throw new Gated.Refused("This work was stopped: the cap of the model is reached.", null, Gated.Refused.CAP); };
            JsonNode freeStopped = verify(DRAFT);
            assertEquals("https://accounts.example/login", freeStopped.path("sign_in").asText(), freeStopped.toString());
            out.put("a free caller's check a limit stopped", freeStopped);
            model.beforeJudge = () -> { };
        } finally { Vouching.FREE.remove(); }

        JsonNode noFigure = underAServiceThatSaysNoFigure(() -> verify(DRAFT));
        assertFalse(noFigure.path("spent").has("usd"), noFigure.toString());
        out.put("under a service that said no figure", noFigure);

        capped();   // last, as for the quick answer
        JsonNode cap = verify(DRAFT, "model", "paid");
        assertTrue(cap.path("said").asText().contains("Nothing was started."), cap.toString());
        // its pages were not fetched because nothing was started: until 2026-12-05 each was said to be cited by no statement
        assertTrue(cap.path("sources").size() > 0, cap.toString());
        for (JsonNode src : cap.path("sources")) { assertFalse(src.path("read").asBoolean(true), src.toString()); assertEquals("nothing was started", src.path("why").asText(), src.toString()); }
        out.put("refused by a cap before it started", cap);
        return out;
    }

    static Set<String> checks(JsonNode r) { Set<String> out = new TreeSet<>(); for (JsonNode c : r.path("claims")) out.add(c.path("check").asText()); return out; }

    @Test
    void everyQuickAnswerInEverySceneKeepsToItsPublishedShape() throws Exception {
        Map<String, JsonNode> scenes = quickScenes();
        assertEquals(9, scenes.size());
        for (Map.Entry<String, JsonNode> s : scenes.entrySet()) assertEquals(List.of(), problems(ResultShapes.of(QUICK), s.getValue(), QUICK, true), s.getKey() + ": " + s.getValue());
    }

    @Test
    void everyDraftCheckInEverySceneKeepsToItsPublishedShape() throws Exception {
        Map<String, JsonNode> scenes = verifyScenes();
        assertEquals(7, scenes.size());
        for (Map.Entry<String, JsonNode> s : scenes.entrySet()) assertEquals(List.of(), problems(ResultShapes.of(VERIFY), s.getValue(), VERIFY, true), s.getKey() + ": " + s.getValue());
    }

    /** The instrument: a field dropped, renamed, of another type or with a word the schema does not list is caught; a field added is not a fault of the shape. */
    @Test
    void aFieldDroppedRenamedOrChangedFailsTheCheckAndOneAddedDoesNot() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        JsonNode r = quick();
        assertEquals(List.of(), problems(ResultShapes.of(QUICK), r, QUICK, true), r.toString());

        ObjectNode dropped = r.deepCopy(); dropped.remove("took_ms");
        assertEquals(List.of("library_quick.took_ms is missing, which the schema marks required"), problems(ResultShapes.of(QUICK), dropped, QUICK, false));
        ObjectNode renamed = r.deepCopy();
        ObjectNode claim = (ObjectNode) renamed.path("claims").get(0);
        claim.set("verdict", claim.remove("check"));
        assertEquals(List.of("library_quick.claims[0].check is missing, which the schema marks required"), problems(ResultShapes.of(QUICK), renamed, QUICK, false));
        ObjectNode retyped = r.deepCopy(); ((ObjectNode) retyped.path("spent")).put("pages", "two");
        assertEquals(1, problems(ResultShapes.of(QUICK), retyped, QUICK, false).size());
        assertTrue(problems(ResultShapes.of(QUICK), retyped, QUICK, false).get(0).startsWith("library_quick.spent.pages is string"));
        ObjectNode reworded = r.deepCopy(); ((ObjectNode) reworded.path("claims").get(0)).put("check", "holds");
        assertEquals(List.of("library_quick.claims[0].check is \"holds\", none of [\"supported\",\"unsupported\",\"cannot_tell\",\"uncited\",\"not_checked\"]"), problems(ResultShapes.of(QUICK), reworded, QUICK, false));
        ObjectNode shape2 = r.deepCopy(); shape2.put("shape", 2);
        assertEquals(1, problems(ResultShapes.of(QUICK), shape2, QUICK, false).size(), "a new shape is a new schema");
        ObjectNode added = r.deepCopy(); added.put("confidence", "high"); ((ObjectNode) added.path("took_ms")).put("judge", 3);
        assertEquals(List.of(), problems(ResultShapes.of(QUICK), added, QUICK, false), "the schema allows a field added later");
        assertEquals(List.of("library_quick.took_ms.judge is a field the schema does not describe", "library_quick.confidence is a field the schema does not describe"),
                problems(ResultShapes.of(QUICK), added, QUICK, true), "and the library's own results carry none it does not describe");

        ObjectNode v = verify(DRAFT).deepCopy();
        ((ArrayNode) v.path("sources")).forEach(s -> ((ObjectNode) s).remove("read"));
        assertEquals(2, problems(ResultShapes.of(VERIFY), v, VERIFY, false).size(), "each source without read: " + problems(ResultShapes.of(VERIFY), v, VERIFY, false));
    }

    // ---- where the shape is published ----

    @Test
    void theSchemaOfEachToolIsGivenByItsNameAndNoneForAnyOther() {
        ObjectNode q = ResultShapes.of(QUICK), v = ResultShapes.of(VERIFY);
        assertEquals("object", q.path("type").asText());
        assertEquals("The result of library_quick", q.path("title").asText());
        assertEquals("The result of library_verify", v.path("title").asText());
        assertTrue(q.path("required").size() > 0 && v.path("required").size() > 0);
        assertNull(ResultShapes.of("library_ask"));
        assertNull(ResultShapes.of("library_research"));
        assertNull(ResultShapes.of(""));
        assertNull(ResultShapes.of(null));
        assertNull(ResultShapes.of("../schemas/library_quick"), "a name, never a path");
        q.put("title", "changed by a caller");
        ((ObjectNode) q.path("properties")).remove("answer");
        assertEquals("The result of library_quick", ResultShapes.of(QUICK).path("title").asText(), "each caller has a copy of its own");
        assertTrue(ResultShapes.of(QUICK).path("properties").has("answer"));
        assertNotEquals(ResultShapes.of(QUICK), ResultShapes.of(VERIFY));
    }

    /** The published copies, in this repository or where the public export puts them (docs/schemas). */
    static Path docs() { return ContainerSettingsTest.repo("docs/public/schemas"); }

    @Test
    void theCopyForPeopleIsTheProgramsOwnByteForByte() throws Exception {
        List<String> files = new ArrayList<>();
        try (var s = Files.list(docs())) { s.forEach(p -> files.add(p.getFileName().toString())); }
        files.sort(null);
        assertEquals(List.of("library_quick.json", "library_verify.json"), files, "one file a tool, and nothing else");
        for (String tool : ResultShapes.TOOLS) {
            assertArrayEquals(ResultShapes.bytes(tool), Files.readAllBytes(docs().resolve(tool + ".json")),
                    "docs/public/schemas/" + tool + ".json is a copy of librarian/src/main/resources/org/researchzosho/librarian/schemas/" + tool + ".json: copy the one you changed over the other");
        }
    }

    /**
     * The fields a protocol row's "Returns {…}" names, by their place ("claims[].check"), each with whether it is marked optional ("?"):
     * the row's notation read as it is written, a field's own fields in braces after its name, a list's in "[{…}]".
     */
    static Map<String, Boolean> rowFields(String returns) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        rowFields(returns.substring(1, returns.length() - 1), "", out);
        return out;
    }

    private static void rowFields(String inner, String prefix, Map<String, Boolean> out) {
        int depth = 0, start = 0;
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') depth--;
            else if (c == ',' && depth == 0) { parts.add(inner.substring(start, i).strip()); start = i + 1; }
        }
        parts.add(inner.substring(start).strip());
        for (String p : parts) {
            int brace = p.indexOf('{'), bracket = p.indexOf('[');
            int cut = brace < 0 ? bracket : bracket < 0 ? brace : Math.min(brace, bracket);
            String head = (cut < 0 ? p : p.substring(0, cut)).replaceAll(":.*$", "").strip();
            boolean optional = head.endsWith("?");
            String name = optional ? head.substring(0, head.length() - 1) : head;
            out.put(prefix + name, optional);
            int open = p.indexOf('{');
            if (open >= 0) rowFields(p.substring(open + 1, p.lastIndexOf('}')), prefix + name + (p.charAt(cut) == '[' ? "[]." : "."), out);
        }
    }

    /** The same for a schema: its fields by their place, each with whether it is optional (not required), to the depth the row names them. */
    static Map<String, Boolean> schemaFields(JsonNode schema, String prefix, Set<String> to) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        Set<String> required = new TreeSet<>();
        schema.path("required").forEach(r -> required.add(r.asText()));
        for (Iterator<String> it = schema.path("properties").fieldNames(); it.hasNext(); ) {
            String f = it.next();
            JsonNode p = schema.path("properties").get(f);
            out.put(prefix + f, !required.contains(f));
            JsonNode inner = p.path("type").asText().equals("array") ? p.path("items") : p;
            String deeper = prefix + f + (p.path("type").asText().equals("array") ? "[]." : ".");
            if (inner.has("properties") && to.stream().anyMatch(k -> k.startsWith(deeper))) out.putAll(schemaFields(inner, deeper, to));
        }
        return out;
    }

    @Test
    void eachRowOfTheProtocolNamesTheFileAndTheSameFieldsRequiredAndOptionalAlike() throws Exception {
        String text = Files.readString(ContainerSettingsTest.repo("docs/public/LIBRARY_PROTOCOL.md"));   // in this repository or the public export's docs/
        for (String tool : ResultShapes.TOOLS) {
            String row = text.lines().filter(l -> l.startsWith("| `" + tool + "` |")).findFirst().orElseThrow();
            assertTrue(row.contains("[schemas/" + tool + ".json](schemas/" + tool + ".json)"), tool + "'s row says where its shape is published");
            int at = row.indexOf("Returns `{");
            assertTrue(at > 0, tool + "'s row says what it returns");
            String returns = row.substring(at + "Returns `".length(), row.indexOf('`', at + "Returns `".length()));
            Map<String, Boolean> named = rowFields(returns);
            assertTrue(named.containsKey("claims[].check") && named.containsKey("checked.not_checked") && named.containsKey("took_ms.total"), "the instrument: the row was read " + named);
            Map<String, Boolean> published = schemaFields(ResultShapes.of(tool), "", named.keySet());
            for (String provenance : List.of("library_id", "library_name", "contract")) assertEquals(Boolean.FALSE, published.remove(provenance), "§2's provenance is in every result");
            assertEquals(named, published, tool + ": the row's Returns and the schema name the same fields, the optional ones with \"?\"");
        }
    }
}
