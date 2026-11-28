package org.researchzosho.drive;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.researchzosho.Stopping;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.openai.OpenAI;

import java.io.IOException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A job's run waits for its model when the model's server is away, and goes on when it answers (0.8.5). Away is a server that cannot be
 * reached, that dropped a request it had taken (it restarted, or the machine froze), that says it is loading or swapping its model (502,
 * 503, 504), or a hosted service that is overloaded or asks for fewer requests after its own waits; an answer about the request (a key
 * refused, no credit, an unknown model, a request too large, a call held to its time limit) is no outage, and ends the run as before.
 *
 * <p>Only the work of a job waits: a thread works for a job {@link #within} its {@link Job}, carried to the threads the work starts by
 * {@link Stopping#carried}. A conversation's turn and a command are not a job, and fail at once as they did. While any thread of a job
 * waits, the job's clock stands still ({@link Job#pausedMs}), so the wait takes nothing of the run's minutes or deadline; the failed call
 * took no turn. The server is looked at after 5 seconds, 10, 20, 30, then every minute, by a request that makes no model load; when it
 * answers, the call is made again. A job whose kind keeps its work is parked after {@link #PARK_MS} of waiting: every thread of it ends
 * as a stop ends it ({@link Parked}), and the job waits in line for its model, its worker free for other work.
 */
public final class ModelWait {

    private ModelWait() { }

    /** The looks at an absent server, in milliseconds: the last one repeats. A test shortens them. */
    public static volatile long[] PACE_MS = {5_000, 10_000, 20_000, 30_000, 60_000};
    /** How long a job whose kind keeps its work waits where it is before it is parked. A test shortens it. */
    public static volatile long PARK_MS = 5 * 60_000L;
    /** How often a wait looks whether the job was stopped or parked. */
    static final long LOOK_MS = 250;

    /** What the job is told of its wait: when it begins, when the model answers again, and when the run is to be parked. */
    public interface Listener {
        /** The first thread of the job began to wait at {@code sinceMillis}; {@code seen} is what the server did, in words. */
        void waiting(long sinceMillis, String drive, String seen);
        /** The model answered again after {@code waitedMs}; the job's wait is over. */
        void back(long waitedMs);
        /** The job is parked: its run ends now and the job waits in line for its model. */
        void park(long sinceMillis, String drive, String seen);
        /** The service the job belongs to ended while it waited: its run ends now, as it would have without the wait, and is not written down. */
        default void ended() { }
    }

    /** Thrown where a parked job's run ends; a stop to every wait of the run, which its runner unwinds as it does a person's stop. */
    public static final class Parked extends Stopping.Requested {
        public Parked() { super("waiting for the model: the run ends here and goes on from its kept work when the model answers"); }
    }

    /** A job's run in this process, as the wait knows it: one waiting clock for all its threads. */
    public static final class Job {
        private final String id;
        private final boolean parks;
        private final BooleanSupplier stop, ended;
        private final Listener listener;
        private int waiters;
        private long since, paused;
        private String drive = "", seen = "";
        private volatile boolean parked, over;

        /** {@code parks}: the kind keeps its work and resumes from it; {@code stop}: the person's stop, which ends a wait within a second. */
        public Job(String id, boolean parks, BooleanSupplier stop, Listener listener) { this(id, parks, stop, () -> false, listener); }

        /**
         * {@code ended}: the service the job belongs to has ended (its line was stopped or given up, or the job's record is gone): no call of
         * the job waits from then on, and a wait going on ends within a look, so the run ends as it would have without waiting and lets go of
         * what it holds. Without it a run whose next call met the absent server again waited on after its service had stopped.
         */
        public Job(String id, boolean parks, BooleanSupplier stop, BooleanSupplier ended, Listener listener) {
            this.id = id == null ? "" : id; this.parks = parks; this.stop = stop == null ? () -> false : stop; this.ended = ended == null ? () -> false : ended;
            this.listener = listener == null ? new Listener() { public void waiting(long s, String d, String w) { } public void back(long ms) { } public void park(long s, String d, String w) { } } : listener;
        }

        public String id() { return id; }
        /** The time the job has waited for its model in this process, the wait going on included: what its clock leaves out. */
        public synchronized long pausedMs() { return paused + (waiters > 0 ? System.currentTimeMillis() - since : 0); }
        /** Since when the job waits, epoch ms; 0 when no thread of it waits. */
        public synchronized long since() { return waiters > 0 ? since : 0; }
        /** Whether the job was parked: every wait of it ends. */
        public boolean parked() { return parked; }

        /** Whether the job's service has ended; the listener is told once. */
        private final AtomicBoolean toldEnded = new AtomicBoolean();
        boolean ended() {
            boolean e;
            try { e = ended.getAsBoolean(); } catch (RuntimeException unreadable) { e = false; }
            if (e && toldEnded.compareAndSet(false, true)) { try { listener.ended(); } catch (RuntimeException ignored) { } }
            return e;
        }
        /**
         * The job's work that needs its model is done (a research run's report is filed): what follows makes no wait, and a call whose model is
         * away fails at once, as it did before 0.8.5 (the settling after a report leaves the rest to the night's housekeeping).
         */
        public void over() { over = true; }

        private void enter(String d, String s) {
            boolean first;
            long at;
            synchronized (this) { first = waiters++ == 0; if (first) { since = System.currentTimeMillis(); drive = d; seen = s; } at = since; }
            if (first) { try { listener.waiting(at, d, s); } catch (RuntimeException ignored) { } }
        }

        private void leave(boolean answered) {
            long waited = -1;
            synchronized (this) {
                if (--waiters == 0) { waited = System.currentTimeMillis() - since; paused += waited; since = 0; }
            }
            if (waited >= 0 && answered && !parked) { try { listener.back(waited); } catch (RuntimeException ignored) { } }
        }

        /** Parks the job once, when its wait has lasted {@link #PARK_MS}; true when it is parked. */
        private boolean parkIfDue() {
            if (!parks) return false;
            long at; String d, s;
            synchronized (this) {
                if (parked) return true;
                if (waiters == 0 || System.currentTimeMillis() - since < PARK_MS) return false;
                parked = true; at = since; d = drive; s = seen;
            }
            try { listener.park(at, d, s); } catch (RuntimeException ignored) { }
            return true;
        }
    }

    private static final ThreadLocal<Job> CURRENT = new ThreadLocal<>();

    /** The job the work on this thread is for; null for a conversation, a command, a test. */
    public static Job current() { return CURRENT.get(); }

    /** {@code work} as the work of {@code job}: a call whose model is away waits for it. */
    public static <T> T within(Job job, Supplier<T> work) {
        Job had = CURRENT.get();
        CURRENT.set(job);
        try { return work.get(); }
        finally { if (had == null) CURRENT.remove(); else CURRENT.set(had); }
    }

    /** {@code work}, to be run on another thread for the job this thread works for. */
    public static <T> Callable<T> carried(Callable<T> work) {
        Job job = CURRENT.get();
        if (job == null) return work;
        return () -> {
            Job had = CURRENT.get();
            CURRENT.set(job);
            try { return work.call(); }
            finally { if (had == null) CURRENT.remove(); else CURRENT.set(had); }
        };
    }

    /**
     * {@code call}, and when it fails because the model at {@code drive} is away and this thread works for a job, the wait and the call
     * again until the model answers ({@link #again}). {@code reachable} says whether the server answers at all, by a look that loads no
     * model; null asks the call itself again at each look.
     */
    public static <T> T untilBack(String drive, BooleanSupplier reachable, Supplier<T> call) {
        Job job = CURRENT.get();
        if (job == null) return call.get();
        try { return call.get(); }
        catch (Stopping.Requested r) { throw r; }
        catch (RuntimeException e) {
            if (away(e) == null) throw e;
            return again(job, drive, reachable, call, e, ModelWait::isAway, PACE_MS, () -> false);
        }
    }

    /**
     * The wait itself, after {@code first} said the model at {@code drive} is away: looks at the pace given, the call again when the server
     * answers, until an answer comes, an answer that is no outage comes (thrown), the person stops the work ({@link Stopping.Requested}),
     * the job is parked ({@link Parked}), or {@code expired} says the caller's own time is up (then {@code first}, or the last outage, is
     * thrown). {@code job} null: a run outside a job, which waits all the same and keeps no clock. Interrupted: the last outage is thrown,
     * the thread's interrupt kept.
     */
    public static <T> T again(Job job, String drive, BooleanSupplier reachable, Supplier<T> call, RuntimeException first, Predicate<Throwable> isAway, long[] pace, BooleanSupplier expired) {
        RuntimeException last = first;
        String seen = away(first);
        if (job != null && (job.over || job.ended())) throw first;   // the report is filed, or the service has ended: no wait
        if (job != null) job.enter(drive == null ? "" : drive, seen == null ? String.valueOf(first.getMessage()) : seen);
        boolean answered = false;
        try {
            for (int i = 0; ; i++) {
                long wait = pace[Math.min(i, pace.length - 1)];
                if (expired.getAsBoolean()) throw last;
                if (!sleep(job, wait)) throw last;
                if (expired.getAsBoolean()) throw last;
                if (reachable != null) {
                    boolean up;
                    try { up = reachable.getAsBoolean(); } catch (Stopping.Requested r) { throw r; } catch (RuntimeException e) { up = false; }
                    if (!up) continue;   // the server still does not answer: no call is made
                }
                try {
                    T back = call.get();
                    answered = true;
                    return back;
                } catch (Stopping.Requested r) {
                    throw r;
                } catch (RuntimeException e) {
                    if (!isAway.test(e)) throw e;
                    last = e;
                }
            }
        } finally {
            if (job != null) job.leave(answered);
        }
    }

    /** Sleeps {@code ms}, looking at the stop and the park; false when the thread was interrupted. */
    private static boolean sleep(Job job, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (true) {
            if (Stopping.requested() || job != null && job.stop.getAsBoolean()) throw new Stopping.Requested();
            if (Thread.currentThread().isInterrupted()) return false;
            if (job != null && (job.parked() || job.parkIfDue())) throw new Parked();
            if (job != null && job.ended()) return false;   // the service ended: the call fails as it would have without the wait
            long left = end - System.currentTimeMillis();
            if (left <= 0) return true;
            try { Thread.sleep(Math.min(LOOK_MS, left)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
    }

    /** Whether {@code e} says the model's server is away ({@link #away}). */
    public static boolean isAway(Throwable e) { return away(e) != null; }

    /**
     * What the server did, in words, when {@code e} says it is away: not reachable, the request lost, loading or busy; null when {@code e}
     * is an answer about the request, a stop, or a call the server held until its time limit, which would only run out again.
     */
    public static String away(Throwable e) {
        if (e == null || e instanceof Stopping.Requested || e instanceof Declined || e instanceof Gated.Refused) return null;
        if (e instanceof DriveClient.Unreachable) return "it does not answer";
        String m = String.valueOf(e.getMessage());
        if (m.startsWith("No model is answering at ")) return "it does not answer";
        if (m.startsWith("drive HTTP 502") || m.startsWith("drive HTTP 503") || m.startsWith("drive HTTP 504")) return "it answers that its model is not ready (HTTP " + m.substring(11, 14) + ")";
        if (m.startsWith("drive HTTP 529")) return "it answers that it is overloaded";
        if (m.startsWith("drive HTTP 429")) return quota(m) ? null : "it answers that it has too many requests";
        for (Throwable c = e instanceof IOException ? e : e.getCause(); c != null; c = c.getCause()) {
            if (c instanceof Stopping.LostRequest) return "it stopped working on the request (it restarted, or it stopped answering)";
            if (c instanceof DriveClient.ErrorStatus s) {
                if (s.status == 502 || s.status == 503 || s.status == 504) return "it answers that its model is not ready (HTTP " + s.status + ")";
                if (s.status == 429) return quota(String.valueOf(s.getMessage())) ? null : "it answers that it has too many requests";
                return null;
            }
            if (c instanceof Anthropic.Refused r) return hosted(r.status, String.valueOf(r.getMessage()));
            if (c instanceof OpenAI.Refused r) return hosted(r.status, String.valueOf(r.getMessage()));
            if (c instanceof HttpConnectTimeoutException) return "it does not answer";
            if (c instanceof HttpTimeoutException || c instanceof JsonProcessingException) return null;
            if (c instanceof IOException io) return String.valueOf(io.getMessage()).contains(" answered HTTP ") ? null : "it cannot be reached";
        }
        return null;
    }

    /** A hosted service's refusal: overloaded, a 5xx, or a rate limit after its own waits, is away; a quota, a cap, a key, the request itself is not. */
    private static String hosted(int status, String message) {
        if (status == 529) return "it answers that it is overloaded";
        if (status >= 500) return "it answers HTTP " + status;
        if (status == 429) return quota(message) ? null : "it answers that it has too many requests";
        return null;
    }

    /** Whether a 429 is a limit that waiting does not lift soon: a quota, the credit, a cap, the day's allowance. */
    static boolean quota(String message) {
        String m = message.toLowerCase(Locale.ROOT);
        return m.contains("quota") || m.contains("credit") || m.contains("billing") || m.contains("spend cap") || m.contains("per-day") || m.contains("per day") || m.contains("daily");
    }
}
