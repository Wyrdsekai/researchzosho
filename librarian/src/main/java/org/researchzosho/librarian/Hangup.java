package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import org.researchzosho.Stopping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * A quick answer or a draft check that a program asked for over HTTP, by its route or by MCP over HTTP, stops when that program closes the
 * connection (2026-12-05). The JDK's web server never tells a handler that its caller has gone, so while the call works the library writes
 * a blank, one space, to the answer every {@link #INTERVAL_MS}: whitespace before the JSON value, which every JSON reader skips. A write
 * that fails means nobody is there to read the answer, and it sets the call's stop, the one its work carries from where the work was made
 * ({@link CallWork#caller}): nothing more is searched, fetched or asked, its line on the ledger says stopped with what it spent, and under
 * an account service its use is ended as stopped. The handler then has nobody to answer, and says so in one line of the library's log.
 *
 * <p>Nothing is written before the call has passed everything that can refuse it with a status of its own and its work has begun
 * ({@link #begun}), and not until one interval after that: a call refused, or ended before its first blank is due, is answered exactly as
 * before, with its status and its Content-Length. The first blank sends the status 200 with it, and the answer follows the blanks with no
 * Content-Length. A fault after that can no longer be told by a status: the connection is closed without a complete answer, which a client
 * sees as a failed call, never an error under the 200 that was sent. The blanks and the answer are written under one lock, and no blank
 * follows the answer. MCP over a local pipe (stdio) has no hang-up to see: there a call is stopped by the client's cancel message
 * ({@code McpServer.serveStdio}).
 *
 * <p>Over MCP a call that carries a progress token, from a client that accepts an event stream, is answered as one (2026-12-05): each
 * stage of the work ({@link CallProgress}) as a {@code notifications/progress} event, an SSE comment where a JSON answer has its blank,
 * and the response as the last event, which ends the stream. The same rule holds: nothing before the work has begun, so a refusal keeps
 * its status and its JSON body; a write that fails is the stop; a fault after the stream began closes it with no response.
 *
 * <p>A client of an MCP revision before 2026-07-28 cancels a call with a message of its own ({@code notifications/cancelled}, a POST of
 * its own). The calls watched here are kept by who asked and the request's id while they work ({@link #cancel}): a cancel from the same
 * caller sets the call's stop, as a hang-up does, and the call is answered with nothing; from anyone else, or for an id not under way, it
 * does nothing.
 */
final class Hangup {
    private static final Logger log = LoggerFactory.getLogger(Hangup.class);
    private static final ObjectMapper M = new ObjectMapper();

    /** How often a blank is written while the call works. */
    static final long INTERVAL_MS = 2_000;

    /** Where the blanks are timed: {@code tick} every {@code ms} until it says false or the returned stop is run. A test drives the ticks itself. */
    interface Ticks { Runnable every(long ms, BooleanSupplier tick); }

    /** The library's own: one shared thread for every call. */
    static volatile Ticks TICKS = Hangup::scheduled;

    /** The work of the call: the route or the tool, run under the call's stop. */
    interface Work<T> { T call() throws IOException; }

    /** The request attribute that holds the call's own. */
    private static final String ATTRIBUTE = "rz.hangup";
    /** The call the work on this thread is, while it runs. */
    private static final ThreadLocal<Hangup> CURRENT = new ThreadLocal<>();

    private final HttpExchange x;
    /** "A quick answer", "A draft check": what the log line names. */
    private final String what;
    /** The progress token of a call answered as an event stream; null for one answered as JSON. */
    private final JsonNode token;
    /** Where the call is kept while it works, by who asked and its id; null for a call no cancel message can name. */
    private final String key;
    /** Set when a cancel message stopped the call, for what the log says. */
    private volatile boolean cancelled;
    /** Whether the work has begun: a stage said before it is not written. */
    private boolean begun;
    /** Set when a blank could not be written: the call's stop. */
    private final AtomicBoolean gone = new AtomicBoolean();
    private final ReentrantLock lock = new ReentrantLock();
    private boolean over, sent;   // under the lock: the work has ended (no blank from now), a blank went out (the status with it)
    private Runnable ticks;   // the handler thread's own

    private Hangup(HttpExchange x, String what, JsonNode token, String key) { this.x = x; this.what = what; this.token = token; this.key = key; }

    /** What the log names the call of the route {@code name} ({@code quick}, {@code verify}); null for every other route, which is answered as before. */
    static String ofRoute(String name) { return name.equals("quick") ? "A quick answer" : name.equals("verify") ? "A draft check" : null; }

    /** The same for an MCP request: a call of {@code library_quick} or {@code library_verify}; null for every other request. */
    static String ofRpc(JsonNode req) {
        if (!req.path("method").asText("").equals("tools/call")) return null;
        String tool = req.path("params").path("name").asText("");
        return tool.startsWith("library_") ? ofRoute(tool.substring("library_".length())) : null;
    }

    /**
     * {@code work} for the request {@code x}, under a stop that a blank written in vain sets. Blanks are written only once the work says it
     * has begun ({@link #begun}), and never after the work has ended: whatever it ended with is answered by {@link #answered}.
     */
    static <T> T watch(HttpExchange x, String what, Work<T> work) throws IOException { return watch(x, what, null, null, null, work); }

    /**
     * The same over MCP: {@code token}, the request's progress token when it carries one and its client accepts an event stream (null:
     * answered as JSON); {@code caller} and {@code id}, who asked as the daemon proved it and the request's id, by which a cancel message
     * of the same caller finds the call (null: none can).
     */
    static <T> T watch(HttpExchange x, String what, JsonNode token, String caller, JsonNode id, Work<T> work) throws IOException {
        String key = caller == null || id == null || id.isNull() ? null : caller + "\n" + id;
        Hangup h = new Hangup(x, what, token, key);
        x.setAttribute(ATTRIBUTE, h);
        if (key != null) UNDER_WAY.put(key, h);
        Hangup had = CURRENT.get();
        CURRENT.set(h);
        try {
            CallProgress.Sink told = token == null ? null : h::progress;
            return Stopping.within(h.gone::get, () -> { try { return CallProgress.within(told, work::call); } catch (IOException e) { throw new Carried(e); } });
        } catch (Carried c) { throw c.io; }
        finally {
            if (had == null) CURRENT.remove(); else CURRENT.set(had);
            if (key != null) UNDER_WAY.remove(key, h);   // however it ended: a cancel from now on finds nothing
            h.end();
        }
    }

    /** Whether the head of {@code x}'s answer has gone out, with the first blank or event (its headers then fixed); false for a call that is not watched. */
    static boolean headSent(HttpExchange x) { return x.getAttribute(ATTRIBUTE) instanceof Hangup h && h.x == x && h.sentNow(); }
    private boolean sentNow() { lock.lock(); try { return sent; } finally { lock.unlock(); } }

    /** The calls under way that a cancel message can name: by who asked and the request's id. */
    private static final Map<String, Hangup> UNDER_WAY = new ConcurrentHashMap<>();

    /**
     * A cancel message ({@code notifications/cancelled}) from {@code caller} naming the request {@code id}: the call of that caller with that
     * id, while it works, stops as it does when its caller hangs up, and is answered with nothing. A call of another caller's, or an id
     * not under way, is left as it is, and nothing says which it was.
     */
    static void cancel(String caller, JsonNode id) {
        if (caller == null || id == null || id.isNull()) return;
        Hangup h = UNDER_WAY.get(caller + "\n" + id);
        if (h == null) return;
        h.cancelled = true;
        h.gone.set(true);
    }

    /** How many calls a cancel message could name now; a test reads it. */
    static int underWay() { return UNDER_WAY.size(); }

    /** An IOException of the work, carried through the stop's wrapper as it was thrown. */
    private static final class Carried extends RuntimeException {
        final IOException io;
        Carried(IOException io) { super(io); this.io = io; }
    }

    /**
     * The work of the call on this thread has begun: it has passed everything that can refuse it with a status of its own (the access, the
     * arguments, the caps and the account's use, the question's own check). From here a blank is written every interval while it works.
     * Nothing for work that no program waits on over HTTP (the chat, the terminal, MCP over stdio).
     */
    static void begun() { Hangup h = CURRENT.get(); if (h != null) h.begin(); }

    private void begin() {
        lock.lock();
        try { if (over || ticks != null) return; begun = true; } finally { lock.unlock(); }
        ticks = TICKS.every(INTERVAL_MS, this::tick);
    }

    /** The head of the answer, the status 200 with it, sent with the first thing written: an event stream, or JSON in pieces. Under the lock. */
    private void head() throws IOException {
        if (sent) return;
        if (token != null) {
            x.getResponseHeaders().set("Content-Type", "text/event-stream");
            x.getResponseHeaders().set("Cache-Control", "no-cache");
            x.getResponseHeaders().set("X-Accel-Buffering", "no");   // a proxy in front passes each event on as it comes
        } else x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.sendResponseHeaders(200, 0);   // no length: the answer is sent in pieces
        sent = true;
    }

    /** One stage of the work, as a progress event on the stream; nothing before the work has begun, after it ended, or once the caller is gone. */
    private void progress(int done, int total, String message) {
        lock.lock();
        try {
            if (!begun || over || gone.get()) return;
            head();
            ObjectNode n = M.createObjectNode();
            n.put("jsonrpc", "2.0");
            n.put("method", "notifications/progress");
            ObjectNode p = n.putObject("params");
            p.set("progressToken", token);
            p.put("progress", done);
            p.put("total", total);
            p.put("message", message);
            OutputStream o = x.getResponseBody();
            o.write(event(M.writeValueAsBytes(n)));
            o.flush();
        } catch (IOException | RuntimeException e) {
            gone.set(true);   // nobody reads the stream: the call stops
        } finally { lock.unlock(); }
    }

    /** A message as one event of the stream. */
    private static byte[] event(byte[] json) {
        byte[] head = "event: message\ndata: ".getBytes(StandardCharsets.UTF_8), tail = "\n\n".getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[head.length + json.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(json, 0, out, head.length, json.length);
        System.arraycopy(tail, 0, out, head.length + json.length, tail.length);
        return out;
    }

    /** What a blank is: a space before JSON, a comment on a stream. */
    private static final byte[] COMMENT = ":\n\n".getBytes(StandardCharsets.UTF_8);

    /** One blank, the status 200 before the first; false when there will be no more: the work has ended, or the caller is gone. */
    private boolean tick() {
        if (!lock.tryLock()) return true;   // the work's end holds the lock: it takes the blanks away, and the answer is never interleaved
        try {
            if (over || gone.get()) return false;
            head();
            OutputStream o = x.getResponseBody();
            if (token != null) o.write(COMMENT); else o.write(' ');
            o.flush();
            return true;
        } catch (IOException | RuntimeException e) {
            gone.set(true);   // nobody reads the answer: the call stops, as its person's stop would stop it
            return false;
        } finally { lock.unlock(); }
    }

    /** The work has ended: no blank after this, and none is waiting to be written. */
    private void end() {
        lock.lock();
        try { over = true; } finally { lock.unlock(); }
        Runnable t = ticks;
        if (t != null) t.run();
    }

    /**
     * The answer of {@code x}, when it is a watched call whose blanks went out: {@code body} after them for a status of 200; nothing and a
     * line in the log when the caller is gone; and for any other status the connection closed without an answer ({@link Cut}). False when
     * no blank went out, and the answer is sent as it always was. {@code bytes} is the body as the reply writes it.
     */
    static boolean answered(HttpExchange x, int status, JsonNode body, byte[] bytes) throws IOException {
        // the call's own is kept with its request (the daemon gives each request attributes of its own, PerRequest), and is taken only for
        // the very exchange it was made for: an answer can never be written to another caller's connection
        return x.getAttribute(ATTRIBUTE) instanceof Hangup h && h.x == x && h.answer(status, body, bytes);
    }

    private boolean answer(int status, JsonNode body, byte[] bytes) throws IOException {
        lock.lock();
        try {
            over = true;
            boolean result = status == 200 && !body.has("error");
            if (gone.get()) { nobody(result); return true; }   // also when the very first blank, the status with it, could not be written
            if (!sent) return false;
            if (status != 200) {
                log.warn("{} could not be finished after it had begun answering, so its connection was closed without an answer: {}", what, body.path("error").path("message").asText(""));
                throw new Cut();
            }
            try (OutputStream o = x.getResponseBody()) { o.write(token != null ? event(bytes) : bytes); }   // on a stream the response is its last event, which ends it
            catch (IOException e) { gone.set(true); nobody(result); }
            return true;
        } finally { lock.unlock(); }
    }

    /** The caller is gone: one line in the log, and the exchange let go. */
    private void nobody(boolean result) {
        if (cancelled) log.info("{} was stopped because the program that asked for it cancelled it.", what);
        else if (result) log.info("{} was ready after the program that asked for it had closed the connection, so nothing was sent.", what);
        else log.info("{} was stopped because the program that asked for it closed the connection.", what);
        try { x.close(); } catch (RuntimeException ignored) { /* the connection is gone already */ }
    }

    /** Thrown out of the handler to close a connection whose status went out with the first blank: the client sees a failed call. */
    static final class Cut extends IOException {
        Cut() { super("the answer had begun, and its connection was closed without one"); }
    }

    // ---- the library's own timing: one shared thread ----

    private static volatile ScheduledThreadPoolExecutor shared;

    private static ScheduledThreadPoolExecutor shared() {
        ScheduledThreadPoolExecutor s = shared;
        if (s != null) return s;
        synchronized (Hangup.class) {
            if (shared == null) {
                ScheduledThreadPoolExecutor e = new ScheduledThreadPoolExecutor(1, r -> { Thread t = new Thread(r, "hangup-blanks"); t.setDaemon(true); return t; });
                e.setRemoveOnCancelPolicy(true);   // a call that ends leaves nothing of its own in the queue
                shared = e;
            }
            return shared;
        }
    }

    /** {@code tick} on the shared thread every {@code ms}, the first after {@code ms}, until it says false or the stop returned is run. */
    static Runnable scheduled(long ms, BooleanSupplier tick) {
        AtomicReference<ScheduledFuture<?>> self = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        ScheduledFuture<?> f = shared().scheduleAtFixedRate(() -> {
            if (done.get() || tick.getAsBoolean()) return;
            done.set(true);
            ScheduledFuture<?> me = self.get();
            if (me != null) me.cancel(false);
        }, ms, ms, TimeUnit.MILLISECONDS);
        self.set(f);
        if (done.get()) f.cancel(false);   // it said false before it knew itself
        return () -> { done.set(true); f.cancel(false); };
    }

    /** How many calls' blanks are waiting on the shared thread now; a test reads it. */
    static int waiting() { ScheduledThreadPoolExecutor s = shared; return s == null ? 0 : s.getQueue().size(); }
}
