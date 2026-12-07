package org.researchzosho.librarian;

/**
 * Where a quick answer or a draft check says which stage it has come to (2026-12-05), for a caller that asked to be told: over MCP a
 * request with a progress token gets {@code notifications/progress} from it, on its own answer as an event stream over HTTP
 * ({@link Hangup}) and as lines before the answer over stdio. A stage says how many stages are done, how many there are, and in a few
 * plain words what is being done now, never a page's text. Nobody listens, nothing is said: the chat, the terminal, a route.
 */
public final class CallProgress {
    private CallProgress() { }

    /** Who listens to the stages of the work on this thread. */
    public interface Sink { void stage(int done, int total, String message); }

    private static final ThreadLocal<Sink> CURRENT = new ThreadLocal<>();

    /** {@code work} with {@code sink} told of its stages; null: nobody listens. */
    public static <T, E extends Exception> T within(Sink sink, Work<T, E> work) throws E {
        Sink had = CURRENT.get();
        CURRENT.set(sink);
        try { return work.call(); }
        finally { if (had == null) CURRENT.remove(); else CURRENT.set(had); }
    }

    /** The work, which may throw what it throws. */
    public interface Work<T, E extends Exception> { T call() throws E; }

    /** The work on this thread has come to a stage: {@code done} of {@code total} are done, and {@code message} is what it does now. */
    static void stage(int done, int total, String message) {
        Sink s = CURRENT.get();
        if (s != null) s.stage(done, total, message);
    }

    /** The quick answer's stages, in order. */
    static final String[] QUICK = {"Searching the web", "Reading the pages", "Checking the pages", "Writing the answer", "Checking each statement against its page"};
    /** The draft check's. */
    static final String[] VERIFY = {"Reading the pages the draft cites", "Checking the pages", "Checking each statement against its page"};
}
