package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A search model's instruction before a query (0.8.5). Qwen3-Embedding, the model the program installs, retrieves with an instruction
 * written before each query and none before the texts it indexes; the program sent every query bare. The instruction belongs to the
 * model, by its name, which the server is asked for when the setting gives only a name of the person's ("embed"): a server of another
 * model is sent the query as it is, and so is any text the index holds.
 */
class QueryInstructionTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String QWEN = "Instruct: Given a web search query, retrieve relevant passages that answer the query\nQuery:";
    final List<HttpServer> servers = new ArrayList<>();

    @AfterEach void stop() { servers.forEach(s -> s.stop(0)); }

    /** A stand-in embeddings server: these paths answer with these bodies, everything else is not found; it keeps the texts it embedded. */
    String serve(Map<String, String> answers, List<String> embedded) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            String path = x.getRequestURI().getPath(), body;
            int code = 200;
            if (path.equals("/v1/embeddings")) {
                JsonNode in = M.readTree(x.getRequestBody().readAllBytes()).path("input");
                ObjectNode r = M.createObjectNode(); ArrayNode data = r.putArray("data");
                List<String> texts = new ArrayList<>();
                if (in.isArray()) in.forEach(t -> texts.add(t.asText())); else texts.add(in.asText());
                for (int i = 0; i < texts.size(); i++) {
                    embedded.add(texts.get(i));
                    ArrayNode e = data.addObject().put("index", i).putArray("embedding");
                    for (int k = 0; k < 8; k++) e.add((texts.get(i).hashCode() >> k & 1) + 0.5);
                }
                body = r.toString();
            } else if (answers.containsKey(path)) body = answers.get(path);
            else { code = 404; body = "not found"; }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(code, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        s.start();
        servers.add(s);
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    @Test void theFormIsTheModelsByItsName() {
        assertEquals(QWEN, Embeddings.queryForm("Qwen/Qwen3-Embedding-0.6B"));
        assertEquals(QWEN, Embeddings.queryForm("/m/Qwen3-Embedding-0.6B-Q8_0.gguf"), "llama.cpp names its model by the file");
        assertEquals(QWEN, Embeddings.queryForm("/data/Qwen3-Embedding-0.6B-97b0c61"), "Text Embeddings Inference by the folder");
        assertEquals("", Embeddings.queryForm("amazon.titan-embed-text-v2:0"));
        assertEquals("", Embeddings.queryForm("intfloat/multilingual-e5-large"));
        assertEquals("", Embeddings.queryForm("embed"), "a name of the person's says nothing of the model");
    }

    @Test void aQueryToQwenCarriesItsInstructionAndATextToIndexDoesNot() throws Exception {
        List<String> embedded = new CopyOnWriteArrayList<>();
        String url = serve(Map.of("/info", "{\"model_id\":\"Qwen/Qwen3-Embedding-0.6B\",\"model_type\":{\"embedding\":{\"pooling\":\"last_token\"}}}"), embedded);
        Embeddings.Embedder e = Embeddings.http(url, "embed", false);
        assertNotNull(e.embedQuery("heat pumps in cold weather"));
        assertNotNull(e.embed("A heat pump moves heat from outside air."));
        assertNotNull(e.embedAll(List.of("Part one.", "Part two.")).get(1));
        assertEquals(List.of(QWEN + "heat pumps in cold weather", "A heat pump moves heat from outside air.", "Part one.", "Part two."), embedded);
    }

    @Test void theModelIsFoundThroughLlamaSwapAndLlamaCpp() throws Exception {
        List<String> swapped = new CopyOnWriteArrayList<>(), direct = new CopyOnWriteArrayList<>();
        String swap = serve(Map.of("/v1/models", "{\"data\":[{\"id\":\"embed\"},{\"id\":\"qwen3.8-27b\"}]}",
                "/upstream/embed/info", "{\"model_id\":\"/data/Qwen3-Embedding-0.6B-97b0c61\"}"), swapped);
        String cpp = serve(Map.of("/v1/models", "{\"object\":\"list\",\"data\":[{\"id\":\"/m/Qwen3-Embedding-0.6B-Q8_0.gguf\"}]}"), direct);
        Embeddings.http(swap, "embed", false).embedQuery("ferries");
        Embeddings.http(cpp, "embed", false).embedQuery("ferries");
        assertEquals(List.of(QWEN + "ferries"), swapped, "llama-swap in front of Text Embeddings Inference");
        assertEquals(List.of(QWEN + "ferries"), direct, "llama.cpp on its own");
    }

    @Test void anotherModelGetsTheQueryAsItIs() throws Exception {
        List<String> embedded = new CopyOnWriteArrayList<>(), silent = new CopyOnWriteArrayList<>();
        String url = serve(Map.of("/info", "{\"model_id\":\"intfloat/multilingual-e5-large\"}"), embedded);
        Embeddings.http(url, "embed", false).embedQuery("ferries");
        assertEquals(List.of("ferries"), embedded);
        String unnamed = serve(Map.of(), silent);   // says nothing of its model
        Embeddings.http(unnamed, "embed", false).embedQuery("ferries");
        assertEquals(List.of("ferries"), silent);
    }

    @Test void theIndexEmbedsASearchAsAQueryAndItsEntriesAsTexts(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Investigation("I-0001-how-do-ferries-run", "How do ferries run?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Answer\n\nThe ferries run on a timetable.\n"));
        List<String> queries = new ArrayList<>(), texts = new ArrayList<>();
        Embeddings.Embedder e = new Embeddings.Embedder() {
            @Override public float[] embed(String text) { texts.add(text); return new float[]{1, 0, 0}; }
            @Override public float[] embedQuery(String query) { queries.add(query); return new float[]{1, 0, 0}; }
            @Override public String modelId() { return "stand-in"; }
        };
        LibrarianIndex index = new LibrarianIndex(store, e);
        index.rebuild();
        texts.clear();
        assertFalse(index.search("ferries timetable", 5).isEmpty());
        assertEquals(List.of("ferries timetable"), queries);
        assertTrue(texts.isEmpty(), "a search's words are a query: " + texts);
    }

    /** A stand-in whose every query is one vector and whose claim sits at a given cosine to it, instructing its queries or not. */
    static Embeddings.Embedder at(double cosine, boolean instructs) {
        return new Embeddings.Embedder() {
            @Override public float[] embed(String text) { return new float[]{(float) cosine, (float) Math.sqrt(1 - cosine * cosine), 0}; }
            @Override public float[] embedQuery(String query) { return new float[]{1, 0, 0}; }
            @Override public boolean instructsQueries() { return instructs; }
            @Override public String modelId() { return "stand-in"; }
        };
    }

    @Test void anInstructedQueryIsHeldToTheFloorsMeasuredWithTheInstruction(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String id = "F-0001-the-ferry-fleet-is-old";
        store.write(new Finding(id, "The ferry fleet is old", List.of(), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "model:test", "2026-11-05T10:00:00Z", "2026-11-05", Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/a", "n/a", "a page")),
                List.of(), null, "Its average age is 24 years.\n"));
        // a claim at a cosine of 0.50 to the search: under the desk's floor for a bare query, over the match floor of an instructed one
        new LibrarianIndex(store, at(0.50, false)).rebuild();
        assertEquals(Set.of(), new LibrarianIndex(store, at(0.50, false)).nearByMeaning("vessels", List.of(id), null));
        assertEquals(Set.of(id), new LibrarianIndex(store, at(0.50, true)).nearByMeaning("vessels", List.of(id), null));
        assertEquals(LibrarianIndex.MIN_COSINE_STRICT, new LibrarianIndex(store, at(0.5, false)).minCosine(true));
        assertEquals(LibrarianIndex.MIN_COSINE, new LibrarianIndex(store, at(0.5, false)).minCosine(false));
        assertEquals(LibrarianIndex.MIN_COSINE_INSTRUCTED, new LibrarianIndex(store, at(0.5, true)).minCosine(false));
        assertEquals(LibrarianIndex.MIN_COSINE_STRICT_INSTRUCTED, new LibrarianIndex(store, at(0.5, true)).minCosine(true));
        // and one at 0.40 is no match for either
        new LibrarianIndex(store, at(0.40, true)).rebuild();
        assertEquals(Set.of(), new LibrarianIndex(store, at(0.40, true)).nearByMeaning("vessels", List.of(id), null));
    }
}
