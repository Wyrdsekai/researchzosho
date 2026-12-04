package org.researchzosho.tools;

/**
 * The parts of one step that a run's trace times beside the step itself: a page's fetch, its conversion, its check. A step that has
 * parts says each as it ends, and a few numbers of what it did (a page's status, its characters, whether it was left out). Nothing is
 * read or kept on a thread where no trace listens: there {@link #here} is null, and a run without a trace pays nothing for it.
 */
public final class Parts {
    private Parts() { }

    /** What listens on this thread: the run's trace, while a step of it runs here. */
    public interface Sink {
        /** The listener's clock, in nanoseconds. */
        long nanos();
        /** {@code part} took from {@code since} (a reading of {@link #nanos}) until now; returns the reading now, for the next part. */
        long took(String part, long since);
        /** A number the step says of what it did: never text. */
        void said(String what, long n);
    }

    private static final ThreadLocal<Sink> SINK = new ThreadLocal<>();

    /** The listener on this thread, or null when none listens. */
    public static Sink here() { return SINK.get(); }

    /** {@code s} listens on this thread from now (null for none); the one it replaces is returned, to be put back. */
    public static Sink use(Sink s) { Sink was = SINK.get(); if (s == null) SINK.remove(); else SINK.set(s); return was; }
}
