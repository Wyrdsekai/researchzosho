package org.researchzosho.librarian;

import org.researchzosho.drive.DriveClient;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * What the model's provider itself says is left on the key a paid run will use (0.8.5), for the sentence a person reads before the run
 * starts ({@link Holds#beforeRun}). One question, free, with that run's key, to the provider's own address for it, and to no other host:
 * OpenRouter's key address, which {@code services check} asks too ({@link OutsideServices#openRouterKey}). Kept a few minutes for each key,
 * so a run of starts does not ask each time. A key with no spending limit set says nothing of what is left, and the line is left out; so it
 * is when the provider does not answer within {@link #WAIT_MS}, refuses or answers in another shape: the run starts as before. Other hosts
 * are not asked: none of the ones the program knows says what is left on a key at an address it may ask with that key alone.
 */
final class ProviderLeft {
    private ProviderLeft() { }

    /** How long what the provider said is kept for a key. */
    static final long KEEP_MS = 5 * 60_000L;
    /** How long a start waits for the provider at most; past it the line is left out, and the start goes on. */
    static volatile long WAIT_MS = 3_000;

    /** The clock the keeping reads; a test sets its own. */
    static volatile LongSupplier NOW = System::currentTimeMillis;

    /** How the question is waited for, at most {@code ms}: on a thread of its own, so a provider that is slow delays no start past it. A test sets its own. */
    interface Wait { OutsideServices.Res within(Callable<OutsideServices.Res> ask, long ms) throws Exception; }

    private static final ExecutorService ASKS = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "provider-left"); t.setDaemon(true); return t; });

    static final Wait THREAD = (ask, ms) -> { Future<OutsideServices.Res> f = ASKS.submit(ask); try { return f.get(ms, TimeUnit.MILLISECONDS); } finally { f.cancel(true); } };
    /** Nothing asked: the line is left out. Every test process starts with it ({@code researchzosho.provider_left=off}); a test of the line sets its own. */
    static final Wait OFF = (ask, ms) -> { throw new IllegalStateException("the provider is not asked here"); };
    static volatile Wait WAIT = "off".equals(System.getProperty("researchzosho.provider_left")) ? OFF : THREAD;

    /** What a provider said of a key: what is left of its limit and the limit, in millionths; and when it was asked. */
    record Left(long remaining, long limit, long at) { }

    private static final Left NOTHING = new Left(-1, -1, 0);
    private static final Map<String, Left> KEPT = new ConcurrentHashMap<>();

    /** Forgets what was kept (a test). */
    static void forget() { KEPT.clear(); }

    /**
     * What the provider of {@code e} says is left on the key a run on it uses; null when it says nothing of it (a host other than OpenRouter,
     * no key kept, no limit set on the key, no answer in time, a refusal).
     */
    static Left of(ModelEntries.Entry e) {
        if (e == null || !DriveClient.openRouter(e.drive()) || WAIT == OFF) return null;   // not asked: nothing kept either
        String key = DriveClient.keyFor(e.drive());
        if (key == null || key.isBlank()) key = DriveClient.hostKey(e.host());
        if (key == null || key.isBlank()) return null;
        String kept = Patrons.sha256(key.strip());   // the key itself is never kept here
        long now = NOW.getAsLong();
        Left k = KEPT.get(kept);
        if (k != null && now - k.at() < KEEP_MS) return k == NOTHING || k.remaining() < 0 ? null : k;
        String asked = key.strip();
        Left left;
        try {
            OutsideServices.OpenRouterKey said = OutsideServices.openRouterKey(WAIT.within(() -> OutsideServices.call(OutsideServices.modelServer(), OutsideServices.openRouterKeyAsked(asked)), WAIT_MS));
            left = said == null || said.limit() == null ? new Left(-1, -1, now) : new Left(Math.round(Math.max(0, said.remaining()) * 1_000_000), Math.round(said.limit() * 1_000_000), now);
        } catch (Exception slowOrRefused) { left = new Left(-1, -1, now); }   // nothing said: the line is left out, and the run starts as before
        KEPT.put(kept, left);
        return left.remaining() < 0 ? null : left;
    }

    /** The provider's name as a person reads it. */
    static String name(ModelEntries.Entry e) { return DriveClient.openRouter(e.drive()) ? "OpenRouter" : e.host(); }
}
