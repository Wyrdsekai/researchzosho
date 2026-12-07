package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The agents' address (2026-12-05): {@code POST /mcp}, the library's MCP server as {@code /rpc} is, with the same access, limits and
 * checks, listing and taking only the tools made for assistants. An assistant chooses badly from seventy tools; it is shown here the few it
 * needs: a cited answer from the web in seconds, a draft checked against the pages it cites, a research run started, how a run is doing
 * and its result, a run stopped, a report read in full, and what the person's own library already holds. There a tool reads or changes,
 * never both: library_job only reads, library_job_stop stops, and library_ask files nothing (McpServer.agentsForm). Which tools those are is a setting,
 * {@code mcp_agent_tools}, a comma list in the order they are listed; {@code /rpc} and the stdio server list every tool, as before.
 */
public final class AgentTools {
    private AgentTools() { }

    private static final Logger LOG = LoggerFactory.getLogger(AgentTools.class);

    /** The address for assistants, and the one with every tool. */
    public static final String PATH = "/mcp", EVERY = "/rpc";
    /** The setting that names the tools shown at {@link #PATH}. */
    public static final String SETTING = "RESEARCHZOSHO_MCP_AGENT_TOOLS";
    /** The tools when the setting names none, in the order they are listed. */
    public static final List<String> UNSET = List.of("library_quick", "library_verify", "library_research", "library_job", "library_job_stop", "library_get", "library_ask");

    /** The names a value lists, each once, in its order, small letters; empty when it lists none. */
    static List<String> named(String value) {
        List<String> out = new ArrayList<>();
        for (String w : (value == null ? "" : value).strip().toLowerCase(Locale.ROOT).split("[\\s,]+")) if (!w.isEmpty() && !out.contains(w)) out.add(w);
        return out;
    }

    /** The names a value lists that are no tool of the server's. */
    static List<String> unknown(String value) {
        List<String> out = new ArrayList<>();
        for (String n : named(value)) if (!McpServer.toolNames().contains(n)) out.add(n);
        return out;
    }

    /** The tools a value lists that are tools, in its order; empty when it lists none. */
    static List<String> known(String value) {
        List<String> out = new ArrayList<>();
        for (String n : named(value)) if (McpServer.toolNames().contains(n)) out.add(n);
        return out;
    }

    private static final Map<String, Boolean> WARNED = new ConcurrentHashMap<>();

    /** The tools shown at {@link #PATH} now: the setting's, read live; the default list when it is unset, or names no tool (said once in the log, and by status). */
    public static List<String> tools() {
        String v = Config.live(SETTING);
        if (v == null || v.isBlank()) return UNSET;
        List<String> t = known(v);
        if (!t.isEmpty()) return t;
        if (WARNED.putIfAbsent(v.strip(), Boolean.TRUE) == null) LOG.warn("The setting mcp_agent_tools reads \"{}\", which names no tool; /mcp shows the six it shows when it is unset.", v.strip());
        return UNSET;
    }

    /** Why a value cannot be mcp_agent_tools', in a sentence; "" when it can (a blank value unsets it). A name that is no tool is said after it is set ({@link #saidOf}). */
    static String refuse(String shortName, String value) {
        if (value == null || value.isBlank()) return "";
        if (named(value).isEmpty()) return shortName + " names the tools an assistant is shown at " + PATH + ", with commas between, such as library_quick, library_research. An empty list is not taken: unset it for the tools it has unless set.";
        if (known(value).isEmpty()) return shortName + " names no tool (" + String.join(", ", named(value)) + "). A tool is named as an assistant's list of tools names it, such as library_quick.";
        return "";
    }

    /** What a value's names that are no tool come to, in a sentence; "" when every name is a tool. */
    static String saidOf(String shortName, String value) {
        List<String> u = unknown(value);
        if (u.isEmpty() || known(value).isEmpty()) return "";
        return shortName + " names " + String.join(", ", u) + (u.size() == 1 ? ", which is no tool" : ", which are no tools") + ": " + PATH + " leaves " + (u.size() == 1 ? "it" : "them") + " out.";
    }

    /** The same of the setting as it reads now, for status: "" when every name it lists is a tool, or it is unset. */
    static String saidNow() {
        String v = Config.live(SETTING);
        if (v == null || v.isBlank()) return "";
        if (known(v).isEmpty()) return "mcp_agent_tools names no tool (" + v.strip() + "): " + PATH + " shows the tools it shows when it is unset.";
        return saidOf("mcp_agent_tools", v);
    }

    /** What a call at {@link #PATH} of a tool it does not offer is told. */
    static String refusal(String tool, List<String> tools) {
        return "This address is for assistants and offers " + String.join(", ", tools) + ". " + tool + " is at " + EVERY + " on the same address, with every other tool.";
    }

    private static final ObjectMapper M = new ObjectMapper();

    /** The shortlist the MCP server holds a request at {@link #PATH} to: the tools now, and the sentence for another. */
    static McpServer.Shortlist shortlist() {
        List<String> tools = tools();
        return new McpServer.Shortlist(tools, tool -> refusal(tool, tools), M.createObjectNode().put("every_tool_at", EVERY));
    }

    /** status's line: where an assistant connects and what it is shown there, and where every tool is. */
    static String statusLine(String address) {
        List<String> tools = tools();
        String base = address.replaceAll("/+$", "");
        return "for an assistant: " + base + PATH + ", with " + tools.size() + (tools.size() == 1 ? " tool" : " tools") + " (" + String.join(", ", tools) + "); every tool is at " + base + EVERY;
    }
}
