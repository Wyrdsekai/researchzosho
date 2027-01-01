package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.mcp.McpClient;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.WebFetchTool;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Batch 2 runner & resilience features:
 * #7 calibrated tool-aware compaction & source-labeled chat summary,
 * #8 critic rewording/duplicate gap sorting & round-2 captured-page hints,
 * #9 model-tiered overflow MCP discovery (mcp_discover + mcp_call),
 * #12 cached raw-capture slice re-read via web_fetch offset without re-fetching.
 */
class Batch2RunnerFeaturesTest {
    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void trimHistoryAccountsForToolSchemasAndCalibratedScale() {
        ArrayNode history = M.createArrayNode();
        history.addObject().put("role", "system").put("content", "System prompt.");
        history.addObject().put("role", "user").put("content", "Question.");
        for (int i = 0; i < 6; i++) {
            history.addObject().put("role", "assistant").put("content", "call " + i);
            history.addObject().put("role", "tool").put("name", "web_fetch").put("content", ("tool payload " + i + " ").repeat(300));
        }

        // Large tool schema blob that pushes prompt tokens over the 70% threshold at scale 1.5
        ArrayNode tools = M.createArrayNode();
        for (int i = 0; i < 8; i++) {
            ObjectNode fn = tools.addObject().put("type", "function").putObject("function");
            fn.put("name", "tool_" + i);
            fn.put("description", "Detailed tool schema description ".repeat(40));
        }

        int cleared = Researcher.trimHistory(history, tools, 12_000, 0.70, 0.50, 1, 1.5);
        assertTrue(cleared > 0, "expected older tool results to be cleared once tool schemas + scale push over threshold");

        // Verify the newest tool turn is preserved while the oldest is cleared
        String lastTool = history.get(history.size() - 1).path("content").asText();
        assertTrue(lastTool.contains("tool payload 5"), "most recent tool turn must stay intact");
        assertTrue(history.get(3).path("content").asText().startsWith("[older observation"), "oldest tool turn should be cleared");
    }

    @Test
    void chatEarlierSummaryIncludesSourceAttributionLabels(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        Librarian.Session s = Librarian.Session.open(store);
        long now = Instant.now().toEpochMilli();
        for (int i = 0; i < 15; i++) {
            ObjectNode u = M.createObjectNode().put("role", "user").put("content", "earlier ask " + i).put("at", now - 20_000L + i * 1_000L);
            ObjectNode a = M.createObjectNode().put("role", "assistant").put("content", "reply " + i).put("at", now - 19_500L + i * 1_000L);
            s.append(u);
            s.append(a);
        }
        Researcher.Drive dummy = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode h, ArrayNode t, int m, String tc) { return M.createObjectNode(); }
            @Override public String classify(ArrayNode m, int max) { return ""; }
            @Override public int contextWindow() { return 32_000; }
        };
        Librarian lib = new Librarian(store, dummy, Librarian.person(), s);
        String summary = lib.earlierSummary(lib.historyStart());
        assertTrue(summary.contains("[user message]"), summary);
        assertTrue(summary.contains("[tool result]"), summary);
        assertTrue(summary.contains("[source unclear]"), summary);
    }

    @Test
    void criticRewordingAndExactDuplicateDetection() {
        List<String> supported = List.of(
                "How were the bronze gears of the Antikythera mechanism cut?",
                "What calendar cycles were engraved on the back dial?"
        );
        assertTrue(Researcher.isExactDuplicateGap("How were the bronze gears of the Antikythera mechanism cut?", supported));
        assertTrue(Researcher.isRewording("How were the Antikythera mechanism bronze gears cut and shaped?", supported));
        assertFalse(Researcher.isRewording("Which modern museums hold surviving X-ray tomograms of the fragments?", supported));
        assertFalse(Researcher.isExactDuplicateGap("Which modern museums hold surviving X-ray tomograms of the fragments?", supported));
    }

    @Test
    void overflowMcpDiscoveryIsTieredByModelAndEnforcesAllowedReadOnlyTools(@TempDir Path tmp) throws Exception {
        // Model-tier eligibility: frontier & >35B large models qualify; <=35B local models and SMALL tier do not
        assertTrue(McpSources.supportsOverflowDispatch("moonshotai/kimi-k3.1-pro", Brain.Tier.LARGE));
        assertTrue(McpSources.supportsOverflowDispatch("anthropic/claude-opus-4.6", Brain.Tier.LARGE));
        assertTrue(McpSources.supportsOverflowDispatch("openai/gpt-6", Brain.Tier.LARGE));
        assertTrue(McpSources.supportsOverflowDispatch("google/gemini-3.5-pro", Brain.Tier.LARGE));
        assertTrue(McpSources.supportsOverflowDispatch("deepseek/deepseek-v4", Brain.Tier.LARGE));
        assertTrue(McpSources.supportsOverflowDispatch("qwen3.8-122b-a10b", Brain.Tier.LARGE));
        assertTrue(McpSources.supportsOverflowDispatch("llama-3.3-70b-instruct", Brain.Tier.LARGE));

        assertFalse(McpSources.supportsOverflowDispatch("qwen3.8-27b", Brain.Tier.LARGE));
        assertFalse(McpSources.supportsOverflowDispatch("qwen3.6-35b-a3b", Brain.Tier.LARGE));
        assertFalse(McpSources.supportsOverflowDispatch("gemma-4-26b-a4b", Brain.Tier.LARGE));
        assertFalse(McpSources.supportsOverflowDispatch("qwen3.8-9b", Brain.Tier.LARGE));
        assertFalse(McpSources.supportsOverflowDispatch("qwen3.5-0.6b", Brain.Tier.LARGE));
        assertFalse(McpSources.supportsOverflowDispatch("moonshotai/kimi-k3.1-pro", Brain.Tier.SMALL));

        // Build 12 synthetic read-only MCP instruments
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        List<Instrument> twelve = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            String toolName = i == 11 ? "geology_strata_lookup" : "lookup_item_" + i;
            String desc = i == 11 ? "Finds stratigraphic columns and fossil beds by formation name." : "Reads item record " + i;
            ObjectNode schema = M.createObjectNode().put("type", "object");
            schema.putObject("properties").putObject("q").put("type", "string");
            twelve.add(new McpSources.McpInstrument(store, "srv", new McpClient.Tool(toolName, "", desc, schema, null), false, ""));
        }

        // When <= LARGE_MAX, no overflow tools are added even for Kimi K3.1 Pro
        List<Instrument> smallSet = McpSources.pickWithOverflow(twelve.subList(0, 5), "test query", Brain.Tier.LARGE, "moonshotai/kimi-k3.1-pro");
        assertEquals(5, smallSet.size());
        assertFalse(smallSet.stream().anyMatch(i -> McpSources.MCP_DISCOVER.equals(i.name())));

        // When > LARGE_MAX: local 27B gets direct 8 only (no overflow dispatch)
        List<Instrument> localPicked = McpSources.pickWithOverflow(twelve, "test query", Brain.Tier.LARGE, "qwen3.8-27b");
        assertEquals(McpSources.LARGE_MAX, localPicked.size());
        assertFalse(localPicked.stream().anyMatch(i -> McpSources.MCP_DISCOVER.equals(i.name())));

        // When > LARGE_MAX: Kimi K3.1 Pro gets 8 direct + mcp_discover + mcp_call
        List<Instrument> frontierPicked = McpSources.pickWithOverflow(twelve, "test query", Brain.Tier.LARGE, "moonshotai/kimi-k3.1-pro");
        assertEquals(McpSources.LARGE_MAX + 2, frontierPicked.size());
        Instrument discover = frontierPicked.stream().filter(i -> McpSources.MCP_DISCOVER.equals(i.name())).findFirst().orElseThrow();
        Instrument caller = frontierPicked.stream().filter(i -> McpSources.MCP_CALL.equals(i.name())).findFirst().orElseThrow();

        // mcp_discover finds the overflow geology tool and outputs its schema
        Instrument.Result discRes = discover.run(M.createObjectNode().put("query", "stratigraphic fossil"), new Researcher.Budget(0), () -> false);
        assertTrue(discRes.observation().contains("srv.geology_strata_lookup"), discRes.observation());
        assertTrue(discRes.observation().contains("schema:"), discRes.observation());

        // mcp_call refuses any tool not in the pre-authorized read-only set
        Instrument.Result denied = caller.run(M.createObjectNode().put("tool", "srv.delete_everything").set("arguments", M.createObjectNode()), new Researcher.Budget(0), () -> false);
        assertTrue(denied.observation().startsWith("ERROR:"), denied.observation());
    }

    @Test
    void webFetchOffsetReadsCachedSliceWithoutRefetchingAndEmitsSliceHint(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        String url = "https://example.org/long-monograph";
        StringBuilder doc = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            doc.append("Paragraph ").append(i).append(": steady historical prose about clockmaking and planetary gearing.\n");
        }
        int markerAt = doc.length();
        doc.append("UNIQUE_TAIL_MARKER: Brass wheel diameter was 129.4 millimeters in section 14.\n");
        for (int i = 0; i < 200; i++) {
            doc.append("Appendix line ").append(i).append(" with extra measurements.\n");
        }
        String full = doc.toString();
        assertTrue(full.length() > WebFetchTool.MAX_CHARS * 2, "test document must span multiple windows");

        RawCapture.capture(store, url, full, "Clockmaking Monograph", "test", "");

        // Using a non-routable/unreached URL works strictly from cache when offset > 0!
        WebFetchTool fetch = new WebFetchTool().policy(ContentPolicy.run(List.of(), null, store));
        String out = fetch.execute(M.createObjectNode().put("url", url).put("offset", markerAt));
        assertTrue(out.contains("cached copy"), out);
        assertTrue(out.contains("UNIQUE_TAIL_MARKER"), out);
        assertTrue(out.contains("offset:") || out.contains("End of captured page"), out);

        // Repeating the exact same url + find + offset triggers ALREADY FETCHED
        String repeat = fetch.execute(M.createObjectNode().put("url", url).put("offset", markerAt));
        assertTrue(repeat.startsWith("ALREADY FETCHED:"), repeat);

        // Requesting a different offset on the same URL succeeds cleanly from cache
        String slice0 = fetch.execute(M.createObjectNode().put("url", url).put("offset", 100));
        assertTrue(slice0.contains("cached copy"), slice0);
        assertTrue(slice0.contains("offset: " + (100 + WebFetchTool.MAX_CHARS)), slice0);

        // sliceOrExcerpt with offset == 0 centers an excerpt on terms within the window
        String ex = WebFetchTool.sliceOrExcerpt(full, "UNIQUE_TAIL_MARKER", 0);
        assertTrue(ex.contains("UNIQUE_TAIL_MARKER"), ex);
        assertTrue(ex.length() <= WebFetchTool.MAX_CHARS + 200, "excerpt stays bounded: " + ex.length());
    }
}
