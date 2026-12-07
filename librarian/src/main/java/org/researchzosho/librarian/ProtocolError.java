package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * A library-protocol error: a stable string {@code code} a patron's runtime can branch on, and a
 * message written as a sentence, because the patron will say it to a person. The JSON-RPC number
 * is what MCP needs; the string is what the contract (docs/LIBRARY_PROTOCOL.md §5) promises.
 */
public final class ProtocolError extends RuntimeException {
    public final String code;
    public final int rpc;
    /** Fields a program can read beside the message (the helplines of a {@code confirm}); null for most errors. */
    public final ObjectNode extra;

    private ProtocolError(String code, int rpc, String message, ObjectNode extra) {
        super(message);
        this.code = code;
        this.rpc = rpc;
        this.extra = extra;
    }

    private ProtocolError(String code, int rpc, String message) {
        this(code, rpc, message, null);
    }

    public static ProtocolError notFound(String what) {
        return new ProtocolError("not_found", -32004, notFoundMessage(what));
    }
    /**
     * The sentence a person reads. A caller that wrote a whole sentence (it ends in a period) is quoted as it
     * is; "entry X", "id X", "job X", "claim X" and "route X" become one; anything else reads
     * "Nothing in the library matches X."
     */
    static String notFoundMessage(String what) {
        String w = what == null ? "" : what.strip();
        if (w.endsWith(".")) return w;
        if (w.startsWith("entry ") || w.startsWith("id ")) return "No entry has the id " + w.substring(w.indexOf(' ') + 1) + ".";
        if (w.startsWith("job ")) return "No research run has the id " + w.substring(4) + ".";
        if (w.startsWith("claim ")) return "No claim has the id " + w.substring(6) + ".";
        if (w.startsWith("route ")) return "Nothing is served at " + w.substring(6) + ".";
        return "Nothing in the library matches " + w + ".";
    }
    public static ProtocolError forbidden(String message) {
        return new ProtocolError("forbidden", -32003, message);
    }
    /** The same with fields beside the message (where a caller with no account signs in, 0.8.7). */
    public static ProtocolError forbidden(String message, ObjectNode extra) {
        return new ProtocolError("forbidden", -32003, message, extra);
    }
    public static ProtocolError noSources() {
        return new ProtocolError("no_sources", -32001,
                "A claim needs at least one source. Add a source and submit it again.");
    }
    public static ProtocolError invalidArgs(String message) {
        return new ProtocolError("invalid_args", -32602, message);
    }
    /** Reserved: there is no daily budget; a host must still accept the code. */
    public static ProtocolError budgetExceeded(String message) {
        return new ProtocolError("budget_exceeded", -32005, message);
    }
    /**
     * Under an account service (0.8.0): a limit on how often an account or an address may ask was reached. The message says which and
     * when to ask again; {@code retry_after} beside it is the seconds, as the HTTP header Retry-After is.
     */
    public static ProtocolError rateLimited(String message, long seconds) {
        ObjectNode extra = JsonNodeFactory.instance.objectNode();
        extra.put("retry_after", seconds);
        return new ProtocolError(RATE_LIMITED, -32008, message, extra);
    }
    /** The code of {@link #rateLimited}. */
    public static final String RATE_LIMITED = "rate_limited";
    public static ProtocolError unavailable(String message) {
        return new ProtocolError("unavailable", -32002, message);
    }
    /** The model declined the step; the message is the library's statement of it. Not an outage: asking again gets the same answer. */
    public static ProtocolError declined(String statement) {
        return new ProtocolError("declined", -32006, statement);
    }
    /**
     * The request needs the person's own yes before anything starts: the message is what to show them (for a question that reads as a
     * person asking about harming themselves, where to find help) and the one sentence that says how to send their yes. Not an outage,
     * and not something a program answers for the person.
     */
    public static ProtocolError confirm(String message) {
        return new ProtocolError(CONFIRM, -32007, message);
    }
    /** The same, with where to find help as data too ({@link CrisisHelp#data}): the language, and each service. */
    public static ProtocolError confirm(String message, ObjectNode help) {
        return new ProtocolError(CONFIRM, -32007, message, help);
    }
    /** The code of {@link #confirm}. */
    public static final String CONFIRM = "confirm";
}
