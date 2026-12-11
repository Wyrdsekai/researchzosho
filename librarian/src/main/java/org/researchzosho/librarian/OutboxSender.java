package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One line of the outbox, sent on to its receiver (2026-12-09: the spending plug-in's sender, made one for each line, so the use notices go
 * by the same key, the same waiting line and the same retries). On a thread of its own, in one process of the service at a time (a duty of
 * the line's own), the line's first entry at a time, in the order it was written, as a JWT signed with the service's key under the line's
 * type. A 2xx is taken. Anything else is sent again 5 seconds on, then 10, 20 and so on, never more than 10 minutes apart, and nothing
 * after it in its line is sent meanwhile; one the receiver refuses with a 4xx five times is set aside for the operator, and the rest go on.
 * Each line keeps its own order, so a receiver that does not answer holds back nothing of another line.
 */
abstract class OutboxSender {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxSender.class);

    /**
     * Where one entry goes and what it says: the path after the line's address, its claims (made with {@link #claims}), whether a receiver
     * with no such call takes it by answering 404 or 405, and the use whose whole it tells ("" for none: an older whole of the same use
     * behind a newer one is dropped).
     */
    record Call(String path, ObjectNode claims, boolean optional, String use) { }

    final AccountStore store;
    private final String holder, dest, duty, url, typ, receiver, threadName;
    private final HttpClient http;
    private final Object bell = new Object();
    private volatile boolean stopped;
    private Thread thread;

    /**
     * {@code dest}: the line ("" the spending plug-in's); {@code duty}: the name one process holds to send it; {@code url}: the receiver's
     * address; {@code typ}: the JWT type its calls carry; {@code receiver}: how the service's log names it ("the spending plug-in").
     */
    OutboxSender(AccountStore store, String holder, String dest, String duty, String url, String typ, String receiver, String threadName, HttpClient http) {
        this.store = store; this.holder = holder; this.dest = dest; this.duty = duty; this.url = url; this.typ = typ; this.receiver = receiver; this.threadName = threadName; this.http = http;
    }

    /** The call one entry of the line makes. */
    abstract Call call(AccountStore.Outgoing o, JsonNode body) throws IOException;

    /** The claims every call carries: who signs, for whom, when, how long, its kind and its own id. */
    static ObjectNode claims(String issuer, String url, String kind, String jti) {
        long now = System.currentTimeMillis() / 1000;
        ObjectNode c = Statement.M.createObjectNode();
        c.put("iss", issuer); c.put("aud", url); c.put("iat", now); c.put("exp", now + PluginSpending.VALID_S); c.put("jti", jti); c.put("kind", kind);
        return c;
    }

    /**
     * A call with its whole answer, the connection included, within {@code ms}, as SPENDING_PLUGIN.md says (round F, money 10: the
     * connection's own five seconds came on top of the answer's).
     */
    static HttpResponse<String> within(HttpClient http, HttpRequest req, long ms) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> f = http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try { return f.get(ms, TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) { f.cancel(true); throw new HttpTimeoutException("no answer within " + ms + " ms"); }
        catch (ExecutionException e) { throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause()); }
    }

    void start() { thread = Thread.ofPlatform().daemon().name(threadName).start(this::run); }
    void stop() { stopped = true; if (thread != null) thread.interrupt(); }
    void wake() { synchronized (bell) { bell.notifyAll(); } }

    private void pause(long ms) throws InterruptedException { synchronized (bell) { if (!stopped) bell.wait(Math.max(1, ms)); } }

    private void run() {
        while (!stopped) {
            try {
                if (!store.duty(duty, holder, 30_000)) { pause(5_000); continue; }   // another process of the service sends now
                AccountStore.Outgoing o = store.outboxHead(dest);
                if (o == null) { pause(2_000); continue; }
                long now = System.currentTimeMillis();
                if (o.nextAt() > now) { pause(Math.min(o.nextAt() - now, 2_000)); continue; }   // the first waits its turn again; the rest wait behind it
                Call call = call(o, Statement.M.readTree(o.body()));
                // an older whole of a use, behind a newer one sent or waiting: dropped, never sent to overwrite it (round F, money 8)
                if (!call.use().isEmpty() && store.outboxNewerFor(dest, call.use(), o.seq())) { store.outboxTaken(o.seq()); LOG.info("An older count of the use {} was dropped: a newer one was told.", call.use()); continue; }
                AccountStore.Signing s = store.signing();
                String token = Statement.signJson(s.key(), s.kid(), call.claims(), typ);
                String why;
                try {
                    HttpResponse<String> r = within(http, HttpRequest.newBuilder(URI.create(url + call.path())).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/jwt")
                            .POST(HttpRequest.BodyPublishers.ofString(token, StandardCharsets.US_ASCII)).build(), 10_000);
                    if (r.statusCode() / 100 == 2 || call.optional() && (r.statusCode() == 404 || r.statusCode() == 405)) {   // a receiver with no such call takes no notices
                        store.outboxTaken(o.seq());
                        if (!call.use().isEmpty()) store.outboxTakenFor(dest, call.use(), o.seq());
                        continue;
                    }
                    // a refusal (a 4xx that is not "too slow" or "too many") counts on its own: timeouts between them neither park nor
                    // reset it (round F, money 8: four timeouts and one 400 parked an entry, and a 429 parked as if final)
                    boolean refusal = r.statusCode() / 100 == 4 && r.statusCode() != 408 && r.statusCode() != 429;
                    int refused = PluginSpending.refusals(o.last()) + (refusal ? 1 : 0);
                    why = "HTTP " + r.statusCode() + (refused > 0 ? "; refused " + refused : "");
                    if (refusal && refused >= PluginSpending.PARK_AFTER) {   // refused, and refused again: it will not be taken; the rest go on
                        store.outboxPark(o.seq(), why);
                        LOG.warn("The entry {} was refused by {} {} times ({}); it is set aside on the operator's page, and what comes after it is sent.", o.id(), receiver, PluginSpending.PARK_AFTER, why);
                        continue;
                    }
                } catch (IOException e) { why = e.toString() + (PluginSpending.refusals(o.last()) > 0 ? "; refused " + PluginSpending.refusals(o.last()) : ""); }
                long wait = Math.min(PluginSpending.BACKOFF_MOST_MS, PluginSpending.BACKOFF_MS << Math.min(o.tries(), 20));
                store.outboxFailed(o.seq(), System.currentTimeMillis() + wait, why);
                if (o.tries() == 0 || o.tries() % 10 == 9) LOG.warn("The entry {} was not taken by {} ({}); it is sent again in {} s, and what comes after it waits.", o.id(), receiver, why, wait / 1000);
            } catch (InterruptedException e) { return; }
            catch (IOException | RuntimeException e) {
                LOG.warn("The outbox's line for {} could not be read: {}", receiver, e.getMessage());
                try { pause(5_000); } catch (InterruptedException ie) { return; }
            }
        }
    }
}
