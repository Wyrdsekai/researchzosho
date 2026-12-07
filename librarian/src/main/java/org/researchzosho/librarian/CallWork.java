package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Stopping;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The work of one call that an agent waits on (a quick answer, a draft check): its threads, which carry the calling thread's stop, purse and
 * phone; its model calls, one a slot and each counted; the refusal of a cap or of the provider's credit that one of them met, kept for the
 * result; its waits, each bounded by a limit of the stage and by the call's ceiling; and its end, which stops what still runs.
 */
class CallWork {
    final AtomicBoolean over = new AtomicBoolean();
    final BooleanSupplier stop = over::get;
    final ExecutorService pool;
    final Semaphore slots;
    final LongSupplier clock;
    final long graceMs;
    final Researcher.Drive drive;
    final AtomicInteger calls = new AtomicInteger(), silent = new AtomicInteger();
    final AtomicReference<Gated.Refused> refused = new AtomicReference<>();
    // what the calling thread's work carries to the threads it starts: the purse its calls go into, the phone it is for
    final DriveClient.Purse purse = DriveClient.purse();
    final String phone = Spend.PHONE.get();
    /** How fast the call's own model calls had their prompts read ({@link DriveClient.Reads}): the pace its next call can be planned by. */
    final DriveClient.Reads reads = new DriveClient.Reads();
    CompletableFuture<Void> ceiling;
    /**
     * The stop of whoever waits on the call (2026-12-04): the chat's stop on the web or the phone, Ctrl-C at the terminal; the one the thread
     * that made the call was under, never asked for when it was under none. The call's threads carry it to every request they make.
     */
    final BooleanSupplier caller = Stopping.current();
    /** How often a wait of the call looks whether it was stopped, as a request's wait does ({@link Stopping}). */
    static final long LOOK_MS = 250;

    /** {@code drive} called no more than {@code slots} at once; {@code graceMs}: how long the end waits for the calls it stopped. */
    CallWork(String name, Researcher.Drive drive, Semaphore slots, LongSupplier clock, long graceMs) {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory named = r -> { Thread t = new Thread(r, name + "-" + n.incrementAndGet()); t.setDaemon(true); return t; };
        this.pool = Executors.newCachedThreadPool(named);
        this.slots = slots;
        this.clock = clock;
        this.graceMs = graceMs;
        this.drive = slotted(drive);
    }

    long now() { return clock.getAsLong(); }

    /** Whether a model call may still start: the time is not up, nothing refused the call, and nobody stopped it. */
    boolean mayGoOn() { return !over.get() && !ceiling.isDone() && refused.get() == null && !stopped(); }

    /** Whether whoever waits on the call stopped it. */
    boolean stopped() {
        try { return caller.getAsBoolean(); } catch (RuntimeException e) { return false; }
    }

    /** Ends the call here when it was stopped: nothing more of it starts, and what it did by then is no result. */
    void stopHere() {
        if (!stopped()) return;
        over.set(true);
        throw new Stopping.Requested("stopped, because whoever waited on it stopped it");
    }

    /** Ends what is still running (a late proposal, a page that never answers), and waits a moment for their calls to give back what they spent. */
    void end() {
        over.set(true);
        pool.shutdownNow();
        try { pool.awaitTermination(Math.max(0, graceMs), TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** {@code work} on a thread of the call's own, under its stop, with the purse and the phone of the calling thread. */
    <T> CompletableFuture<T> async(Callable<T> work) {
        DriveClient.Purse p = purse;
        String ph = phone;
        DriveClient.Reads r = reads;
        Callable<T> carried = Stopping.carried(() -> {
            DriveClient.Purse had = DriveClient.useFor(p);
            DriveClient.Reads hadReads = DriveClient.readsInto(r);
            String hadPhone = Spend.PHONE.get();
            if (ph != null) Spend.PHONE.set(ph);
            try {
                return Stopping.within(stop, () -> {
                    Stopping.check();   // the call ended, or whoever waits on it stopped it: nothing more of it starts
                    try { return work.call(); }
                    catch (RuntimeException e) { throw e; }
                    catch (Exception e) { throw new CompletionException(e); }
                });
            } finally {
                DriveClient.useFor(had);
                DriveClient.readsInto(hadReads);
                if (hadPhone == null) Spend.PHONE.remove(); else Spend.PHONE.set(hadPhone);
            }
        });
        CompletableFuture<T> f = new CompletableFuture<>();
        try { pool.execute(() -> { try { f.complete(carried.call()); } catch (Throwable t) { f.completeExceptionally(t); } }); }
        catch (RejectedExecutionException e) { f.completeExceptionally(e); }
        return f;
    }

    /** The drive with one model call at a time per slot, each counted; a refusal of the caps or the provider's credit is kept for the result. */
    Researcher.Drive slotted(Researcher.Drive d) {
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return inSlot(() -> d.chat(messages, tools, maxTokens, toolChoice)); }
            @Override public String classify(ArrayNode messages, int maxTokens) { return said(inSlot(() -> d.classify(messages, maxTokens))); }
            @Override public String prose(ArrayNode messages, int maxTokens) { return said(inSlot(() -> d.prose(messages, maxTokens))); }
            @Override public ObjectNode decide(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return inSlot(() -> d.decide(messages, tools, maxTokens, toolChoice)); }
            @Override public int contextWindow() { return d.contextWindow(); }
            @Override public DeclineJudge declineJudge() { return d.declineJudge(); }
            @Override public String model() { return d.model(); }
        };
    }

    /** A model's answer, counted as silent when it is empty: a call whose model gave nothing at all says so. */
    private String said(String answer) {
        if (answer == null || answer.isBlank()) silent.incrementAndGet();
        return answer;
    }

    <T> T inSlot(Supplier<T> call) {
        try { slots.acquire(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Stopping.Requested(); }
        try {
            Stopping.check();
            calls.incrementAndGet();
            return call.get();
        } catch (Gated.Refused r) { refused.compareAndSet(null, r); throw r; }
        finally { slots.release(); }
    }

    /** A refusal in what a stage gave back, kept for the result. */
    void note(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof Gated.Refused r) { refused.compareAndSet(null, r); return; }
    }

    /** Waits for {@code stage}, at most until {@code limit} (null for none) or the ceiling, or until whoever waits on the call stops it. */
    void waitFor(CompletableFuture<?> stage, CompletableFuture<?> limit) {
        List<CompletableFuture<?>> any = new ArrayList<>(List.of(stage, ceiling));
        if (limit != null) any.add(limit);
        CompletableFuture<Object> first = CompletableFuture.anyOf(any.toArray(CompletableFuture[]::new));
        while (true) {
            if (stopped()) { over.set(true); return; }   // looked at four times a second, as a request's wait looks
            try { first.get(LOOK_MS, TimeUnit.MILLISECONDS); return; }
            catch (TimeoutException notYet) { /* look again */ }
            catch (ExecutionException | CompletionException ignored) { return; }   // the stage failed: what it gave is read below
            catch (InterruptedException e) { Thread.currentThread().interrupt(); over.set(true); return; }
        }
    }
}
